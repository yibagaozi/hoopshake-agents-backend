package com.cnsportiot.cloud.ops.tool;

import java.util.Map;

/**
 * 运维工具入参读取小工具(与 harness 的 {@code ToolArgs} 同源,因后者包私有故在运维包内自备一份,
 * 保持"运维包自包含")。LLM/HTTP 传来的值可能是 String/Number,统一宽松解析
 */
final class OpsToolArgs {

    private OpsToolArgs() {}

    static int getInt(Map<String, Object> args, String key, int def) {
        Object v = args == null ? null : args.get(key);
        if (v instanceof Number n) {
            return n.intValue();
        }
        if (v != null && !String.valueOf(v).isBlank()) {
            try {
                return Integer.parseInt(String.valueOf(v).trim());
            } catch (NumberFormatException ignore) {
                // 落回默认
            }
        }
        return def;
    }

    /** 读整数并夹到 [min, max] */
    static int getInt(Map<String, Object> args, String key, int def, int min, int max) {
        return Math.min(Math.max(getInt(args, key, def), min), max);
    }

    static boolean getBool(Map<String, Object> args, String key, boolean def) {
        Object v = args == null ? null : args.get(key);
        if (v instanceof Boolean b) {
            return b;
        }
        if (v != null) {
            String t = String.valueOf(v).trim().toLowerCase();
            if (t.equals("true") || t.equals("1") || t.equals("yes")) {
                return true;
            }
            if (t.equals("false") || t.equals("0") || t.equals("no")) {
                return false;
            }
        }
        return def;
    }

    /** 读 UUID;缺省或格式不对返回 null */
    static java.util.UUID getUuid(Map<String, Object> args, String key) {
        String s = getString(args, key);
        if (s == null) {
            return null;
        }
        try {
            return java.util.UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static String getString(Map<String, Object> args, String key) {
        Object v = args == null ? null : args.get(key);
        return (v == null || String.valueOf(v).isBlank()) ? null : String.valueOf(v).trim();
    }
}
