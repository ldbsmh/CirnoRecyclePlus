package nep.timeline.cirno.configs.settings;

import com.google.gson.JsonArray;
import com.google.gson.JsonDeserializationContext;
import com.google.gson.JsonDeserializer;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonSerializationContext;
import com.google.gson.JsonSerializer;

import java.lang.reflect.Type;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code extraFreezeAllowedApps} 的 Gson 适配器: 同时接受「数组」和「map 布尔」两种写法.
 *
 * <p>2026-12-13 起用户要求的格式是手写 {@code "包名": true}:
 * <pre>{@code
 * "extraFreezeAllowedApps": {
 *   "com.miui.gallery#0": true,
 *   "com.android.systemui": true
 * }
 * }</pre>
 * 为了不让更早的预览版配置 (数组形式) 被判成「配置损坏」, 反序列化时数组会按「每项都是 true」处理;
 * 序列化统一写成 map 形式, 方便用户手改.
 */
public class ForceFreezeMapAdapter
        implements JsonSerializer<Map<String, Boolean>>, JsonDeserializer<Map<String, Boolean>> {

    @Override
    public Map<String, Boolean> deserialize(JsonElement json, Type typeOfT, JsonDeserializationContext context)
            throws JsonParseException {
        Map<String, Boolean> result = new LinkedHashMap<>();
        if (json == null || json.isJsonNull())
            return result;

        if (json.isJsonArray()) {
            JsonArray array = json.getAsJsonArray();
            for (JsonElement element : array) {
                if (element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isString())
                    result.put(element.getAsString(), Boolean.TRUE);
            }
            return result;
        }

        if (json.isJsonObject()) {
            JsonObject object = json.getAsJsonObject();
            for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
                JsonElement value = entry.getValue();
                boolean enabled = value != null && value.isJsonPrimitive()
                        && value.getAsJsonPrimitive().isBoolean() && value.getAsBoolean();
                result.put(entry.getKey(), enabled);
            }
        }
        return result;
    }

    @Override
    public JsonElement serialize(Map<String, Boolean> src, Type typeOfSrc, JsonSerializationContext context) {
        JsonObject object = new JsonObject();
        if (src != null) {
            for (Map.Entry<String, Boolean> entry : src.entrySet()) {
                if (entry.getKey() == null)
                    continue;
                // true / false 都保留: 手写的 "包名#uid": false 用来覆盖裸包名的 true,
                // 若只写 true, 下一次保存就会把精确关闭项删掉. null 没有意义, 直接跳过.
                if (entry.getValue() != null)
                    object.add(entry.getKey(), new JsonPrimitive(entry.getValue()));
            }
        }
        return object;
    }
}
