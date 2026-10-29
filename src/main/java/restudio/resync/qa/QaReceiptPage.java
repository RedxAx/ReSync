package restudio.resync.qa;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class QaReceiptPage {
    private QaReceiptPage() { }

    static boolean direct(Map<String, Object> receipt) { return fits(receipt, new int[]{2048, 8192}, 0); }

    static Map<String, Object> select(Map<String, Object> receipt, Map<String, Object> selection) {
        if (selection.containsKey("pointer") && !(selection.get("pointer") instanceof String)) throw new IllegalArgumentException("QA result pointer must be text");
        String pointer = (String) selection.getOrDefault("pointer", "/result");
        if (pointer.length() > 2048 || !pointer.isEmpty() && !pointer.startsWith("/")) throw new IllegalArgumentException("QA result pointer must use JSON Pointer syntax");
        Object selected = receipt;
        if (!pointer.isEmpty()) for (String token : pointer.substring(1).split("/", -1)) {
            if (token.matches(".*~(?:[^01]|$).*")) throw new IllegalArgumentException("QA result pointer escape is invalid");
            String key = token.replace("~1", "/").replace("~0", "~");
            if (selected instanceof Map<?, ?> object && object.containsKey(key)) selected = object.get(key);
            else if (selected instanceof List<?> array && key.matches("0|[1-9][0-9]*") && new BigDecimal(key).compareTo(BigDecimal.valueOf(array.size())) < 0) selected = array.get(Integer.parseInt(key));
            else throw new IllegalArgumentException("The QA result pointer does not exist: " + pointer);
        }
        int offset = integer(selection, "offset", 0, 0, Integer.MAX_VALUE);
        int limit = integer(selection, "limit", 20, 1, 50);
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("pointer", pointer);
        page.put("offset", offset);
        int total;
        int end;
        int[] budget = {2048, 8192};
        List<Map<String, Object>> entries = new ArrayList<>();
        if (selected instanceof Map<?, ?> object) {
            total = object.size();
            end = Math.min(total, Math.addExact(Math.min(offset, total), limit));
            int index = 0;
            for (Map.Entry<?, ?> entry : object.entrySet()) {
                if (index >= offset && index < end) entries.add(entry(entry.getKey().toString(), pointer + "/" + escape(entry.getKey().toString()), entry.getValue(), budget));
                index++;
                if (index >= end) break;
            }
            page.put("kind", "object");
            page.put("entries", List.copyOf(entries));
        } else if (selected instanceof List<?> array) {
            total = array.size();
            end = Math.min(total, Math.addExact(Math.min(offset, total), limit));
            for (int index = offset; index < end; index++) entries.add(entry(Integer.toString(index), pointer + "/" + index, array.get(index), budget));
            page.put("kind", "array");
            page.put("entries", List.copyOf(entries));
        } else if (selected instanceof String text) {
            total = text.length();
            if (offset > total) throw new IllegalArgumentException("QA result offset exceeds the selected text");
            if (offset > 0 && offset < total && Character.isLowSurrogate(text.charAt(offset)) && Character.isHighSurrogate(text.charAt(offset - 1))) throw new IllegalArgumentException("QA text offset splits a character");
            end = Math.min(total, offset + Math.min(8192, total - offset));
            if (end < total && end > offset && Character.isHighSurrogate(text.charAt(end - 1))) end--;
            page.put("kind", "string");
            page.put("value", text.substring(offset, end));
        } else {
            total = 1;
            end = 1;
            page.put("kind", selected == null ? "null" : selected instanceof Boolean ? "boolean" : "number");
            if (selected != null) page.put("value", selected);
        }
        if (offset > total) throw new IllegalArgumentException("QA result offset exceeds the selected value");
        page.put("total", total);
        page.put("nextOffset", end);
        page.put("complete", end == total);
        Map<String, Object> response = new LinkedHashMap<>(receipt);
        response.remove("result");
        if (receipt.get("result") instanceof Map<?, ?> result && result.get("operationSucceeded") instanceof Boolean succeeded) response.put("operationSucceeded", succeeded);
        response.put("resultDeferred", true);
        response.put("page", Map.copyOf(page));
        return Map.copyOf(response);
    }

    private static Map<String, Object> entry(String key, String pointer, Object value, int[] budget) {
        int[] remaining = budget.clone();
        boolean inline = value != null && fits(value, remaining, 0);
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("key", key);
        entry.put("pointer", pointer);
        entry.put("expanded", inline);
        if (inline) { entry.put("value", value); budget[0] = remaining[0]; budget[1] = remaining[1]; }
        else entry.put("kind", value == null ? "null" : value instanceof Map<?, ?> ? "object" : value instanceof List<?> ? "array" : value instanceof String ? "string" : value instanceof Boolean ? "boolean" : "number");
        return Map.copyOf(entry);
    }

    private static boolean fits(Object value, int[] budget, int depth) {
        if (depth > 16 || --budget[0] < 0) return false;
        if (value instanceof Map<?, ?> object) {
            for (Map.Entry<?, ?> entry : object.entrySet()) {
                budget[1] -= entry.getKey().toString().length();
                if (budget[1] < 0 || !fits(entry.getValue(), budget, depth + 1)) return false;
            }
        } else if (value instanceof List<?> array) {
            for (Object entry : array) if (!fits(entry, budget, depth + 1)) return false;
        } else if (value != null) budget[1] -= value.toString().length();
        return budget[1] >= 0;
    }

    private static int integer(Map<String, Object> selection, String field, int fallback, int min, int max) {
        if (!selection.containsKey(field)) return fallback;
        if (!(selection.get(field) instanceof Number number)) throw new IllegalArgumentException("QA result " + field + " must be an integer");
        int value = new BigDecimal(number.toString()).intValueExact();
        if (value < min || value > max) throw new IllegalArgumentException("QA result " + field + " is out of range");
        return value;
    }

    private static String escape(String token) { return token.replace("~", "~0").replace("/", "~1"); }
}
