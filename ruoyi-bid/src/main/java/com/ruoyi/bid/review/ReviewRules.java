package com.ruoyi.bid.review;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 只接受完整可解析的技术条款。未识别片段永远生成阻断行。 */
final class ReviewRules {
    static final String VERSION = "numeric-zh-1";
    static final String REPORT = "THIRD_PARTY_REPORT";

    record Source(long version, long chunk, int start, String text) {}
    record Requirement(String metric, String operator, BigDecimal threshold, String unit, String text) {}
    record Clause(Source source, String no, boolean mandatory, String context, List<Requirement> requirements) {}
    record Fact(Source source, String metric, String context, String kind, BigDecimal value, String unit,
                int start, int end, String quote) {}
    record Citation(Fact fact, String relation) {}
    record Finding(Requirement requirement, Verdict verdict, String reason, List<Citation> citations) {}
    record Row(Clause clause, List<Finding> findings, Verdict verdict, String reason, String response) {}

    enum Verdict { MET, INSUFFICIENT, NOT_MET, CONFLICT }

    private static final String METRIC = "(并发用户数|响应时间|事务成功率)";
    private static final String NUMBER = "((?:[0-9]{1,3}(?:,[0-9]{3}){1,5}|[0-9]{1,16})(?:\\.[0-9]{1,8})?)";
    private static final String VALUE = "\\s*" + NUMBER + "\\s*(人|用户|users|毫秒|秒|ms|s|%|％)";
    private static final Pattern HEADER = Pattern.compile(
            "^([A-Za-z0-9][A-Za-z0-9.\\-]{0,94})[\\s:：]+(?:[\\[【](强制|可选|非强制)[]】]\\s*)?(.+)$");
    private static final Pattern CONDITION = Pattern.compile(METRIC
            + "\\s*(>=|<=|>|<|=|≥|≤|大于等于|小于等于|大于|小于|等于|至少|不低于|不超过)" + VALUE);
    private static final Pattern OBSERVED = Pattern.compile("(实测|最大|上限)?" + METRIC
            + "(上限)?\\s*(?:为|=|:|：)?" + VALUE);
    private static final Pattern CONTEXT = Pattern.compile("工况\\s*[=：:]\\s*([\\p{L}\\p{N}_.\\-]{1,64})");
    private static final Pattern SEPARATOR = Pattern.compile("[，、；;]|,(?![0-9])");
    private static final Map<String, String> METRICS = Map.of(
            "并发用户数", "concurrentUsers", "响应时间", "responseTime", "事务成功率", "successRate");

    static Clause parse(Source source) {
        Matcher header = HEADER.matcher(trim(source.text()));
        if (!header.matches()) {
            return unknown(source, "待核对-" + source.chunk());
        }
        String no = header.group(1);
        String context = null;
        List<Requirement> requirements = new ArrayList<>();
        var metrics = new HashSet<String>();
        for (String segment : SEPARATOR.split(header.group(3), -1)) {
            String text = segment.strip();
            Matcher scope = CONTEXT.matcher(text);
            if (scope.matches() && context == null) {
                context = scope.group(1);
            } else if (!text.matches("(?:须提供|需提供)?第三方检测报告")) {
                Matcher match = CONDITION.matcher(text);
                if (!match.matches() || !metrics.add(match.group(1))) {
                    return unknown(source, no);
                }
                String metric = METRICS.get(match.group(1));
                String op = switch (match.group(2)) {
                    case ">", "大于" -> "GT";
                    case ">=", "≥", "至少", "大于等于", "不低于" -> "GTE";
                    case "<", "小于" -> "LT";
                    case "<=", "≤", "小于等于", "不超过" -> "LTE";
                    default -> "EQ";
                };
                String unit = normalize(match.group(4));
                BigDecimal value = decimal(match.group(3));
                if (!valid(metric, unit, value) || (metric.equals("concurrentUsers") && !op.startsWith("GT"))) {
                    return unknown(source, no);
                }
                requirements.add(new Requirement(metric, op, value, unit, text));
            }
        }
        if (context == null || requirements.isEmpty()) {
            return unknown(source, no);
        }
        return new Clause(source, no, header.group(2) == null || "强制".equals(header.group(2)), context, requirements);
    }

    static Clause unknown(Source source, String no) {
        return new Clause(source, no, true, "",
                List.of(new Requirement("manualReview", "TEXT", null, null, source.text())));
    }

    static List<Fact> facts(Source source, String metadataContext) {
        String line = trim(source.text());
        int offset = source.start() + source.text().indexOf(line);
        String context = null;
        List<Fact> facts = new ArrayList<>();
        int cursor = 0;
        for (String segment : SEPARATOR.split(line, -1)) {
            String text = segment.strip();
            int start = offset + cursor + segment.indexOf(text);
            cursor += segment.length() + 1;
            Matcher scope = CONTEXT.matcher(text);
            if (scope.matches() && context == null) {
                context = scope.group(1);
                continue;
            }
            Matcher m = OBSERVED.matcher(text);
            if (!m.matches()) {
                return List.of();
            }
            String metric = METRICS.get(m.group(2));
            boolean limit = m.group(3) != null || (m.group(1) != null && !"实测".equals(m.group(1)));
            String unit = normalize(m.group(5));
            BigDecimal value = decimal(m.group(4));
            if (!valid(metric, unit, value) || (limit && !metric.equals("concurrentUsers"))) {
                return List.of();
            }
            facts.add(new Fact(source, metric, null, limit ? "LIMIT" : "OBSERVATION",
                    value, unit, start, start + text.length(), text));
        }
        if (context != null && metadataContext != null && !context.equals(metadataContext)) {
            return List.of();
        }
        String scope = context == null ? metadataContext : context;
        if (scope == null || scope.isBlank()) {
            return List.of();
        }
        return facts.stream().map(f -> new Fact(source, f.metric(), scope, f.kind(), f.value(), f.unit(),
                f.start(), f.end(), f.quote())).toList();
    }

    // 无法确认工况或无法整体解析的报告段落也需留痕，否则有效正例可能掩盖未读出的反例。
    static List<Fact> evidence(Source source, String metadataContext) {
        List<Fact> parsed = facts(source, metadataContext);
        if (!parsed.isEmpty()) return parsed;
        return List.of(new Fact(source, "*", "", "TEXT", null, null, source.start(),
                source.start() + source.text().length(), source.text()));
    }

    static Row assess(Clause clause, List<Fact> facts) {
        List<Finding> findings = clause.requirements().stream()
                .map(r -> evaluate(r, clause.context(), facts)).toList();
        Verdict verdict = findings.stream().map(Finding::verdict).max(Enum::compareTo).orElseThrow();
        String reason = findings.stream().filter(f -> f.verdict() != Verdict.MET)
                .map(Finding::reason).collect(Collectors.joining("；"));
        String response = switch (verdict) {
            case CONFLICT -> "证据存在冲突，待核实。" + reason;
            case NOT_MET -> "存在技术偏差。" + reason;
            case INSUFFICIENT -> "待补证或澄清。" + reason;
            case MET -> "在工况“" + clause.context() + "”下，第三方检测报告支持以下指标："
                    + findings.stream().map(f -> f.citations().stream().filter(c -> "SUPPORT".equals(c.relation()))
                        .findFirst().orElseThrow().fact().quote()).collect(Collectors.joining("，")) + "。";
        };
        return new Row(clause, findings, verdict, reason, response);
    }

    private static Finding evaluate(Requirement r, String context, List<Fact> facts) {
        if (r.threshold() == null) {
            return new Finding(r, Verdict.INSUFFICIENT, "请人工核对原文、条款结构和测试工况", List.of());
        }
        List<Citation> citations = new ArrayList<>();
        boolean support = false;
        boolean refute = false;
        boolean ambiguous = false;
        boolean mixedLoads = false;
        BigDecimal tested = null;
        BigDecimal maximum = null;
        for (Fact fact : facts) {
            if ("TEXT".equals(fact.kind())) {
                ambiguous = true;
                citations.add(new Citation(fact, "INCONCLUSIVE"));
                continue;
            }
            if (!context.equals(fact.context())) continue;
            if ("concurrentUsers".equals(fact.metric())) {
                if ("LIMIT".equals(fact.kind())) {
                    mixedLoads |= maximum != null && maximum.compareTo(fact.value()) != 0;
                    maximum = fact.value();
                } else {
                    mixedLoads |= tested != null && tested.compareTo(fact.value()) != 0;
                    tested = fact.value();
                }
            }
            if (!r.metric().equals(fact.metric())) continue;
            int cmp = millis(fact.value(), fact.unit()).compareTo(millis(r.threshold(), r.unit()));
            boolean matches = switch (r.operator()) {
                case "GT" -> cmp > 0;
                case "GTE" -> cmp >= 0;
                case "LT" -> cmp < 0;
                case "LTE" -> cmp <= 0;
                case "EQ" -> cmp == 0;
                default -> throw new IllegalStateException("无法识别的比较符");
            };
            // 低负载实测点不能反证产品容量上限。
            boolean pointOnly = fact.metric().equals("concurrentUsers") && fact.kind().equals("OBSERVATION");
            if (matches) support = true;
            else if (!pointOnly) refute = true;
            citations.add(new Citation(fact, matches ? "SUPPORT" : pointOnly ? "INCONCLUSIVE" : "REFUTE"));
        }
        if (mixedLoads || (tested != null && maximum != null && tested.compareTo(maximum) > 0)) {
            return new Finding(r, Verdict.CONFLICT, "同名工况存在不同负载或容量上限矛盾，请拆分工况", citations);
        }
        if (ambiguous && !(support && refute)) {
            return new Finding(r, Verdict.INSUFFICIENT, "第三方报告含无法核实的片段，请核对原文及工况", citations);
        }
        Verdict verdict = support && refute ? Verdict.CONFLICT : refute ? Verdict.NOT_MET
                : support ? Verdict.MET : Verdict.INSUFFICIENT;
        String reason = switch (verdict) {
            case MET -> "同工况第三方报告支持";
            case INSUFFICIENT -> citations.isEmpty() ? "缺少同工况有效第三方报告：" + r.text()
                    : "实测点未达到要求，无法推断容量上限：" + r.text();
            case NOT_MET -> "实测值或能力上限不满足：" + r.text();
            case CONFLICT -> "有效报告结论相反：" + r.text();
        };
        return new Finding(r, verdict, reason, citations);
    }

    private static String trim(String text) {
        String line = text.strip();
        return line.endsWith("。") ? line.substring(0, line.length() - 1) : line;
    }

    private static BigDecimal millis(BigDecimal value, String unit) {
        return unit.equals("s") ? value.movePointRight(3) : value;
    }

    private static String normalize(String unit) {
        return switch (unit) {
            case "人", "用户" -> "users";
            case "秒" -> "s";
            case "毫秒" -> "ms";
            case "％" -> "%";
            default -> unit;
        };
    }

    private static BigDecimal decimal(String value) {
        return new BigDecimal(value.replace(",", ""));
    }

    private static boolean valid(String metric, String unit, BigDecimal value) {
        if (value.precision() - value.scale() > 16) return false;
        return switch (metric) {
            case "concurrentUsers" -> "users".equals(unit) && value.scale() == 0;
            case "responseTime" -> "s".equals(unit) || "ms".equals(unit);
            case "successRate" -> "%".equals(unit) && value.compareTo(BigDecimal.valueOf(100)) <= 0;
            default -> false;
        };
    }
}
