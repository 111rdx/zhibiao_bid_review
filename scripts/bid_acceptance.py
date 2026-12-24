"""在隔离开发库验收智标研判。在本机创建独立项目和模拟文档，运行后保留归档及审计记录。
用两个不同的、获授 bid:* 所需功能的测试账号登录，设置 BID_OWNER_TOKEN、
BID_REVIEWER_TOKEN（不带 Bearer）和可选的 BID_TEST_PORT。仅使用 Python 3 标准库。
"""
import io
import json
import os
import time
import uuid
import zipfile
from concurrent.futures import ThreadPoolExecutor
from urllib.error import HTTPError
from urllib.request import build_opener, ProxyHandler, Request
from xml.sax.saxutils import escape

BASE = "http://127.0.0.1:" + str(int(os.getenv("BID_TEST_PORT", "8080")))
OWNER = os.environ["BID_OWNER_TOKEN"]
REVIEWER = os.environ["BID_REVIEWER_TOKEN"]
ROOT = "/bid/v1/projects"
PRODUCT = {"productCode": "X1", "productVersion": "3.2"}
REPORT = dict(PRODUCT, evidenceType="THIRD_PARTY_REPORT")
REQUIREMENT = "T-3.2 [强制] 并发用户数 > 20000 人，响应时间 < 1 秒，事务成功率 >= 99.9%，第三方检测报告，工况=标准负载"


def docx(line):
    data = io.BytesIO()
    with zipfile.ZipFile(data, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("[Content_Types].xml", """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
          <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
          <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
          </Types>""")
        z.writestr("_rels/.rels", """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
          <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
          </Relationships>""")
        z.writestr("word/document.xml", f"""<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
          <w:body><w:p><w:r><w:t>{escape(line)}</w:t></w:r></w:p></w:body></w:document>""")
    return data.getvalue()


def form(fields, data):
    boundary = uuid.uuid4().hex
    parts = [f'--{boundary}\r\nContent-Disposition: form-data; name="{k}"\r\n\r\n{v}\r\n'.encode()
             for k, v in fields.items()]
    parts.append((f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="sample.docx"\r\n'
                  'Content-Type: application/vnd.openxmlformats-officedocument.wordprocessingml.document\r\n\r\n').encode())
    parts.extend([data, f"\r\n--{boundary}--\r\n".encode()])
    return "multipart/form-data; boundary=" + boundary, b"".join(parts)


def call(path, body=None, *, token=OWNER, method=None, key=None, expected=200, file=None, headers=None):
    request_headers = dict(headers or {})
    if token:
        request_headers["Authorization"] = "Bearer " + token
    data = None
    if body is not None:
        if key != "":
            request_headers["Idempotency-Key"] = key or uuid.uuid4().hex
        if file is not None:
            request_headers["Content-Type"], data = form(body, file)
        else:
            request_headers["Content-Type"] = "application/json"
            data = json.dumps(body, ensure_ascii=False).encode()
    try:
        response = build_opener(ProxyHandler({})).open(Request(BASE + path, data, request_headers, method=method), timeout=30)
    except HTTPError as ex:
        response = ex
    with response:
        raw = response.read()
        if response.status not in (expected if isinstance(expected, tuple) else (expected,)):
            raise AssertionError((path, response.status, raw[:400].decode(errors="replace")))
        if response.headers.get_content_type() == "text/event-stream":
            return raw.decode()
        if raw.startswith(b"PK"):
            assert "no-store" in response.headers["Cache-Control"]
            return zipfile.ZipFile(io.BytesIO(raw))
        result = json.loads(raw)
        assert result["code"] == (200 if response.status < 300 else response.status), (path, result.get("msg"))
        return result if path == "/getInfo" else result["data"]


def wait_task(project, task_id, expected="SUCCEEDED"):
    for _ in range(120):
        task = call(f"{project}/tasks/{task_id}")
        if task["status"] not in ("QUEUED", "RUNNING"):
            assert task["status"] == expected, task
            return task
        time.sleep(0.25)
    raise AssertionError("任务超时")


def main():
    owner = str(call("/getInfo")["user"]["userId"])
    reviewer = str(call("/getInfo", token=REVIEWER)["user"]["userId"])
    assert owner != reviewer
    assert call(ROOT, token=None, expected=401)["errorCode"] == "UNAUTHENTICATED"
    body = {"name": "自动验收", "projectCode": "TEST-" + uuid.uuid4().hex}
    assert call(ROOT, body, key="", expected=400)["errorCode"] == "IDEMPOTENCY_KEY_REQUIRED"
    key = uuid.uuid4().hex
    created = call(ROOT, body, key=key)
    assert call(ROOT, body, key=key) == created
    assert call(ROOT, dict(body, name="另一项目"), key=key, expected=409)["errorCode"] == "IDEMPOTENCY_CONFLICT"
    project = ROOT + "/" + created["projectId"]
    assert call(ROOT + "?keyword=" + body["projectCode"])["total"] == 1
    assert call(project, token=REVIEWER, expected=404)["errorCode"] == "RESOURCE_NOT_FOUND"
    call(project + "/members/" + owner + "/remove", {"lockVersion": 0}, expected=409)
    call(project + "/members/" + reviewer, {"lockVersion": 0, "role": "REVIEWER"}, method="PUT")
    assert call(project + "/members")["total"] == 2
    call(project + "/archive", {"lockVersion": 0, "reason": "旧版本"}, expected=409)
    print("PASS 项目、权限、最后一名负责人、幂等与并发版本", flush=True)

    def upload(kind, line, **metadata):
        params = dict(metadata, kind=kind, title="验收材料 " + kind)
        data = docx(line)
        key = uuid.uuid4().hex
        uploaded = call(project + "/documents", params, file=data, key=key, expected=202)
        assert call(project + "/documents", params, file=data, key=key, expected=202) == uploaded
        task = wait_task(project, uploaded["taskId"])
        assert task["result"]["versionId"] == uploaded["versionId"] and task["traceId"] and task["attempts"] >= 1
        history = call(project + "/documents/" + uploaded["documentId"] + "/versions")["rows"]
        assert history[0]["status"] == "READY" and history[0]["taskId"] == task["taskId"]
        prefix = project + "/versions/" + uploaded["versionId"] + "/chunks"
        chunk = call(prefix)["rows"][0]
        assert call(prefix + "/" + chunk["chunkId"])["body"] == line
        return uploaded["versionId"]

    def publish(version, revision, expected=200):
        return call(project + "/versions/" + version + "/publish",
                    {"lockVersion": 1, "knowledgeRevision": revision}, expected=expected)

    def review(revision):
        accepted = call(project + "/reviews", dict(PRODUCT, knowledgeRevision=revision), expected=202)
        task = wait_task(project, accepted["taskId"])
        path = project + "/reviews/" + task["result"]["reviewId"]
        detail = call(path)
        assert detail["status"] == "DRAFT" and detail["runConfig"]["clauseCount"] == 1
        assert detail["runConfig"]["mode"] in ("DETERMINISTIC", "RULES_WITH_AI_DRAFT")
        return path, call(path + "/clauses?clauseNo=T-3.2")["rows"][0]

    # 两个候选版本均不应影响已发布清单。失败原因来自解析器，页面可直接展示。
    failed = call(project + "/documents", dict(kind="EVIDENCE", title="异常材料", **REPORT),
                  file=docx(""), expected=202)
    rejected = wait_task(project, failed["taskId"], "FAILED")
    assert not rejected["error"]["retryable"]
    call(project + "/tasks/" + failed["taskId"] + "/retry", dict(lockVersion=rejected["lockVersion"]), expected=409)
    revisions_path = project + "/documents/" + failed["documentId"] + "/versions"
    revised = call(revisions_path, dict(lockVersion=0, **REPORT),
                   file=docx("工况=标准负载，事务成功率 99.9%"), expected=202)
    cancel = project + "/tasks/" + revised["taskId"] + "/cancel"
    result = call(cancel, dict(lockVersion=0, reason="撤回候选材料"), expected=(200, 409))
    if result.get("status") == "CANCELLED":
        wait_task(project, revised["taskId"], "CANCELLED")
        assert call(revisions_path)["rows"][0]["status"] == "FAILED"
    else:
        wait_task(project, revised["taskId"])
    assert call(project)["knowledgeRevision"] == 0
    assert call(revisions_path)["total"] == 2
    print("PASS 异步解析失败、不可重试错误、修订与取消竞态", flush=True)

    tender = upload("TENDER", REQUIREMENT)
    with ThreadPoolExecutor(2) as pool:
        results = list(pool.map(lambda _: publish(tender, 0, (200, 409)), range(2)))
    assert sum("knowledgeRevision" in x for x in results) == 1
    assert call(project)["knowledgeRevision"] == 1
    report = upload("EVIDENCE", "工况=标准负载，实测并发用户数 22000 人，响应时间 820 ms", **REPORT)
    assert publish(report, 1)["knowledgeRevision"] == 2
    assert call(project + "/documents")["total"] == 3
    query = dict(PRODUCT, query="响应时间", knowledgeRevision=2)
    assert call(project + "/search", query, key="")["rows"]
    assert not call(project + "/search", dict(query, productVersion="4.0"), key="")["rows"]
    old, clause = review(2)
    assert [r["verdict"] for r in clause["requirements"]] == ["MET", "MET", "INSUFFICIENT"]
    assert call(old + "/submit", {"knowledgeRevision": 2, "lockVersion": 0}, expected=422)["errorCode"] == "REVIEW_BLOCKED"
    gap = call(old + "/gaps", dict(clauseId=clause["clauseId"], requirementId=clause["requirements"][2]["requirementId"],
                                   assigneeId=owner, reason="缺少事务成功率"))
    assert call(project + "/archive", dict(lockVersion=call(project)["lockVersion"], reason="测试"), expected=409)["errorCode"] == "PROJECT_BUSY"
    print("PASS 材料、并发发布、关键词检索、产品版本隔离与缺证拦截", flush=True)
    evidence = upload("EVIDENCE", "工况=标准负载，事务成功率 99.9%", **REPORT)
    gap_path = project + "/gaps/" + gap["gapId"]
    call(gap_path + "/submit", dict(lockVersion=0, versionId=evidence))
    assert publish(evidence, 2)["staleReviewCount"] == 1
    assert call(old)["status"] == "STALE"
    current, clause = review(3)
    assert clause["verdict"] == "MET" and len(clause["citations"]) == 3
    resolved = call(gap_path + "/resolve", dict(lockVersion=1, action="CLOSE", newReviewId=call(current)["reviewId"], reason="新报告足以证明"))
    assert resolved["status"] == "CLOSED" and call(project + "/gaps")["total"] == 1
    assert call(project + "/reviews")["total"] == 2
    edit = dict(lockVersion=0, responseText="在标准负载下，三项指标均满足要求。",
                citationIds=[item["citationId"] for item in clause["citations"]])
    call(current + "/clauses/" + clause["clauseId"], edit, method="PUT")
    sent = call(current + "/submit", dict(knowledgeRevision=3, lockVersion=1))
    snapshot = sent["snapshotId"]
    assert call(current + "/snapshots/" + snapshot)["payloadHash"]
    approval = dict(knowledgeRevision=3, lockVersion=2, snapshotId=snapshot, decision="APPROVE", comment="已核验原文")
    call(current + "/decisions", approval, expected=403)
    approved = call(current + "/decisions", approval, token=REVIEWER)
    assert approved["status"] == "APPROVED" and call(current + "/decisions")["total"] == 1
    call(current + "/decisions", approval, token=REVIEWER, expected=409)
    print("PASS 补证结案、审查重跑、引用、快照、独立审批及重复审批拦截", flush=True)

    export = call(current + "/exports", dict(snapshotId=snapshot, knowledgeRevision=3, lockVersion=3, format="XLSX"), expected=202)
    wait_task(project, export["taskId"])
    tasks = call(project + "/tasks?pageSize=1", token=REVIEWER)
    assert tasks["total"] > 1 and len(tasks["rows"]) == 1
    latest = tasks["rows"][0]
    assert latest["taskId"] == export["taskId"] and latest["exportId"] == export["exportId"]
    assert latest["status"] == "SUCCEEDED" and latest["progress"] == 100
    assert not ({"input", "inputJson", "result", "error", "objectKey"} & latest.keys())
    events = call(project + "/tasks/" + export["taskId"] + "/events",
                  headers={"Accept": "text/event-stream", "Last-Event-ID": "1"})
    assert "event:complete" in events and "id:1\n" not in events, events[:300]
    path = project + "/exports/" + export["exportId"]
    assert call(path)["downloadable"] and not call(path, token=REVIEWER)["downloadable"]
    with call(path + "/file") as workbook:
        assert "xl/worksheets/sheet1.xml" in workbook.namelist()
    call(path + "/file", token=REVIEWER, expected=403)
    amendment = upload("AMENDMENT", REQUIREMENT.replace("20000", "25000"), targetVersionId=tender,
                       effectiveAt="2025-01-01T00:00:00Z", affectedClauseNos='["T-3.2"]')
    publish(amendment, 3)
    assert call(current)["status"] == "STALE" and call(current + "/decisions")["total"] == 1
    assert call(path + "/file", expected=409)["errorCode"] == "KNOWLEDGE_CHANGED"
    assert review(4)[1]["verdict"] == "INSUFFICIENT"

    # 项目角色变更后，历史编辑人仍在作者集合内。
    amended = call(project + "/documents?kind=AMENDMENT")["rows"][0]
    params = dict(lockVersion=amended["lockVersion"], targetVersionId=tender,
                  affectedClauseNos='["T-3.2"]', effectiveAt="2025-01-02T00:00:00Z")
    next_version = call(project + "/documents/" + amended["documentId"] + "/versions", params,
                        file=docx(REQUIREMENT.replace("[强制]", "[可选]").replace("< 1 秒", "< 0.8 秒")), expected=202)
    wait_task(project, next_version["taskId"])
    publish(next_version["versionId"], 4)
    other, optional = review(5)
    assert optional["verdict"] == "NOT_MET" and not optional["mandatory"]
    blocked = call(other + "/submit", dict(lockVersion=0, knowledgeRevision=5), expected=422)
    assert any(item["code"] == "DEVIATION_REQUIRED" for item in blocked["blockers"])
    for role in ("EDITOR", "REVIEWER"):
        call(project + "/members/" + reviewer, dict(role=role, lockVersion=call(project)["lockVersion"]), method="PUT")
        if role == "EDITOR":
            correction = dict(lockVersion=0, responseText="响应时间实测 820 毫秒，存在偏差。",
                              citationIds=[c["citationId"] for c in optional["citations"]], deviationNote="比要求高 20 毫秒")
            call(other + "/clauses/" + optional["clauseId"], correction, method="PUT", token=REVIEWER)
    frozen = call(other + "/submit", dict(lockVersion=1, knowledgeRevision=5))
    decision = dict(knowledgeRevision=5, lockVersion=2, snapshotId=frozen["snapshotId"],
                    decision="APPROVE", comment="尝试复核本人编辑的内容")
    denied = call(other + "/decisions", decision, token=REVIEWER, expected=403)
    assert denied["errorCode"] == "SELF_APPROVAL"
    # 再发布一份有效证明，过期待审单必须无法批准。
    invalidation = upload("EVIDENCE", "工况=标准负载，响应时间 750 ms", **REPORT)
    publish(invalidation, 5)
    changed = call(other + "/decisions", decision, token=REVIEWER, expected=409)
    assert changed["errorCode"] == "KNOWLEDGE_CHANGED"
    assert review(6)[1]["verdict"] == "CONFLICT"
    print("PASS 非强制偏差披露、编辑人转复核人、送审后版本变化、证据冲突", flush=True)
    call(project + "/members/" + reviewer + "/remove", dict(lockVersion=call(project)["lockVersion"]))
    call(project + "/tasks", token=REVIEWER, expected=404)
    call(project + "/versions/" + tender + "/chunks", token=REVIEWER, expected=404)
    call(project + "/archive", dict(lockVersion=call(project)["lockVersion"], reason="验收完成"))
    assert call(project)["status"] == "ARCHIVED"
    call(project + "/reviews", dict(PRODUCT, knowledgeRevision=6), expected=409)
    print("PASS SSE 续传、XLSX 导出、公告更正、旧版下载阻断、撤权和归档", flush=True)


if __name__ == "__main__":
    main()
