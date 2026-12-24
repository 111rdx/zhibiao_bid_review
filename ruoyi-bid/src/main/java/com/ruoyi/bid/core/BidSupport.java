package com.ruoyi.bid.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;

public final class BidSupport {
    private static final JsonMapper JSON = JsonMapper.builder().findAndAddModules()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build();

    private BidSupport() {}

    public static BidException invalid(String message) {
        return new BidException(400, "INVALID_ARGUMENT", message);
    }

    public static BidException missing() {
        return new BidException(404, "RESOURCE_NOT_FOUND", "资源不存在或无权访问。");
    }

    public static BidException conflict(String code, String message) {
        return new BidException(409, code, message);
    }

    public static void checkLock(int actual, Integer expected) {
        if (expected == null || expected < 0) throw invalid("请提供有效的 lockVersion。");
        if (actual != expected) throw conflict("VERSION_CONFLICT", "数据已更新，请刷新后再试。");
    }

    public static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法序列化业务记录", e);
        }
    }

    public static Map<String, Object> map(String json) {
        try {
            return JSON.readValue(json, new TypeReference<>() {});
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("业务记录格式错误", e);
        }
    }

    public static String hash(String value) {
        return hash(value.getBytes(StandardCharsets.UTF_8));
    }

    public static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static long insert(JdbcTemplate db, String sql, Object... args) {
        var key = new GeneratedKeyHolder();
        db.update(connection -> {
            var ps = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            return ps;
        }, key);
        return Objects.requireNonNull(key.getKey()).longValue();
    }
}
