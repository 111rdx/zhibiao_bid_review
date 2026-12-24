package com.ruoyi.bid.core;

import com.ruoyi.common.utils.ServletUtils;
import java.util.List;
import java.util.Map;

public record PageArgs(int pageNum, int pageSize) {
    public PageArgs {
        if (pageNum < 1 || pageSize < 1 || pageSize > 100 || (long) pageNum * pageSize > Integer.MAX_VALUE)
            throw BidSupport.invalid("页码须为正整数，每页数量为 1 至 100。");
    }

    public static PageArgs current() {
        try {
            var request = ServletUtils.getRequest();
            String number = request.getParameter("pageNum");
            String size = request.getParameter("pageSize");
            return new PageArgs(number == null ? 1 : Integer.parseInt(number),
                    size == null ? 20 : Integer.parseInt(size));
        } catch (NumberFormatException e) {
            throw BidSupport.invalid("分页参数必须是整数。");
        }
    }

    public int offset() { return (pageNum - 1) * pageSize; }

    public Map<String, Object> result(List<?> rows, long total) {
        return Map.of("rows", rows, "total", total);
    }
}
