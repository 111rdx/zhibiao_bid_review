package com.ruoyi.web.core.config;

import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.media.*;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.parameters.RequestBody;
import io.swagger.v3.oas.models.responses.ApiResponse;
import org.springdoc.core.customizers.GlobalOpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

/** 补齐由统一请求入口读取、Springdoc 无法从方法签名推导的字段。 */
@Configuration
public class BidOpenApi {
    @Bean
    GlobalOpenApiCustomizer bidContract() {
        return api -> api.getPaths().forEach((path, item) -> {
            if (!path.startsWith("/bid/v1/")) return;
            item.readOperationsMap().forEach((method, operation) -> {
                if (method == PathItem.HttpMethod.GET) {
                    if (path.matches(".*/(projects|members|documents|versions|chunks|reviews|clauses|gaps|decisions)$")) {
                        operation.addParametersItem(page("pageNum", 1, Integer.MAX_VALUE));
                        operation.addParametersItem(page("pageSize", 20, 100));
                    }
                    if (path.endsWith("/events")) stream(operation, "text/event-stream", new StringSchema());
                    if (path.endsWith("/file"))
                        stream(operation, "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", new BinarySchema());
                } else if (!path.endsWith("/search")) {
                    operation.addParametersItem(new Parameter().name("Idempotency-Key").in("header").required(true)
                            .description("为每个新操作生成唯一值。仅在原请求重试时复用。")
                            .schema(new StringSchema().minLength(1).maxLength(128)));
                    boolean upload = path.endsWith("/documents") || path.endsWith("/versions");
                    if (upload) upload(operation, path.endsWith("/versions"));
                    if (upload || path.endsWith("/reviews") || path.endsWith("/exports") || path.endsWith("/retry")) {
                        operation.getResponses().remove("200");
                        operation.getResponses().addApiResponse("202", new ApiResponse().description("任务已受理，请按 taskId 查询进度"));
                    }
                }
            });
        });
    }

    private Parameter page(String name, int value, int maximum) {
        return new Parameter().name(name).in("query").schema(new IntegerSchema()._default(value)
                .minimum(java.math.BigDecimal.ONE).maximum(java.math.BigDecimal.valueOf(maximum)));
    }

    private void stream(Operation op, String type, Schema<?> schema) {
        op.getResponses().addApiResponse("200", new ApiResponse().description("成功")
                .content(new Content().addMediaType(type, new MediaType().schema(schema))));
    }

    private void upload(Operation op, boolean revision) {
        var parameters = new ArrayList<>(op.getParameters());
        parameters.removeIf(p -> "fields".equals(p.getName()) || "files".equals(p.getName()));
        op.setParameters(parameters);
        var form = new ObjectSchema();
        form.addProperty("file", new BinarySchema());
        if (revision) {
            form.addProperty("lockVersion", new IntegerSchema());
            form.setRequired(List.of("file", "lockVersion"));
        } else {
            form.addProperty("kind", new StringSchema()._enum(List.of("TENDER","EVIDENCE","AMENDMENT")));
            form.addProperty("title", new StringSchema());
            form.setRequired(List.of("file","kind","title"));
        }
        for (String field : List.of("productCode","productVersion","evidenceType","testContext","validUntil",
                                    "targetVersionId","effectiveAt","affectedClauseNos")) {
            form.addProperty(field, new StringSchema());
        }
        op.setRequestBody(new RequestBody().required(true)
                .description("仅填写当前材料类别的字段。affectedClauseNos 使用 JSON 数组字符串。")
                .content(new Content().addMediaType("multipart/form-data", new MediaType().schema(form))));
    }
}
