package com.ruoyi.bid.core;

import com.ruoyi.common.utils.ServletUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import static com.ruoyi.bid.core.BidSupport.json;

@Component
public class BidAudit {
    private final JdbcTemplate db;
    private static final Pattern RESOURCE = Pattern.compile("/(projects|members|documents|reviews|gaps|versions|tasks|exports|chunks)/(\\d{1,19})(?=/|$)");

    public BidAudit(JdbcTemplate db) { this.db = db; }

    static String trace() {
        var request = ServletUtils.getRequest();
        if (request.getAttribute("bid.trace") == null)
            request.setAttribute("bid.trace", UUID.randomUUID().toString());
        return (String) request.getAttribute("bid.trace");
    }

    void request(Long project, long user, String action, String outcome, Map<String, ?> summary) {
        String type = action.split(":")[0];
        Long id = project;
        var matcher = RESOURCE.matcher(ServletUtils.getRequest().getRequestURI());
        while (matcher.find()) {
            String name = matcher.group(1);
            type = name.substring(0, name.length() - 1);
            try { id = Long.parseLong(matcher.group(2)); }
            catch (NumberFormatException ignored) { id = null; }
        }
        if ("review:edit".equals(action)) {
            var vars = (Map<?, ?>) ServletUtils.getRequest().getAttribute(
                    org.springframework.web.servlet.HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
            type = "review";
            id = Long.valueOf(vars.get("reviewId").toString());
        }
        record(project, user, action, type, id, outcome, summary, trace());
    }

    public void record(Long project, long actor, String action, String type, Long id, String outcome,
                       Map<String, ?> summary, String trace) {
        db.update("""
            INSERT INTO bid_audit(project_id,actor_id,action,resource_type,resource_id,outcome,summary,trace_id)
            VALUES(?,?,?,?,?,?,?,?)
            """, project, actor, action, type, id, outcome, json(summary), trace);
    }
}
