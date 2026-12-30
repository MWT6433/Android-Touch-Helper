package com.zfdang.touchhelper;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** V1 wire format validation. No schema migration and no writes during load. */
final class LegacyRuleCodec {
    static final int MAX_BYTES=1024*1024, MAX_RULES=4096;
    private static final int MAX_DEPTH=16, MAX_TOKENS=180000;
    private LegacyRuleCodec() {}

    private static IllegalArgumentException invalid() {
        // Do not include potentially personal rule text in logs or exceptions.
        return new IllegalArgumentException("Invalid V1 rules");
    }

    private static JsonElement parse(String value) {
        if(value==null || value.length()>MAX_BYTES ||
                value.getBytes(StandardCharsets.UTF_8).length>MAX_BYTES)throw invalid();
        try(JsonReader reader=new JsonReader(new StringReader(value))) {
            reader.setStrictness(Strictness.STRICT);
            JsonElement result=read(reader,0,new int[]{0});
            if(reader.peek()!=JsonToken.END_DOCUMENT)throw invalid();
            return result;
        } catch(IOException|IllegalStateException|NumberFormatException e) {throw invalid();}
    }

    private static JsonElement read(JsonReader reader,int depth,int[] tokens)throws IOException {
        if(depth>MAX_DEPTH || ++tokens[0]>MAX_TOKENS)throw invalid();
        switch(reader.peek()) {
            case BEGIN_OBJECT:
                reader.beginObject();JsonObject object=new JsonObject();
                while(reader.hasNext()) {
                    String key=reader.nextName();
                    if(object.has(key))throw invalid();
                    object.add(key,read(reader,depth+1,tokens));
                }
                reader.endObject();return object;
            case BEGIN_ARRAY:
                reader.beginArray();JsonArray array=new JsonArray();
                while(reader.hasNext())array.add(read(reader,depth+1,tokens));
                reader.endArray();return array;
            case STRING:return new JsonPrimitive(reader.nextString());
            case NUMBER:
                String raw=reader.nextString();
                if(raw.length()>24)throw invalid();
                return new JsonPrimitive(new BigDecimal(raw));
            case BOOLEAN:return new JsonPrimitive(reader.nextBoolean());
            case NULL:reader.nextNull();return JsonNull.INSTANCE;
            default:throw invalid();
        }
    }

    private static JsonObject object(JsonElement value) {
        if(value==null || !value.isJsonObject())throw invalid();
        return value.getAsJsonObject();
    }
    // Older exports omit optional fields or serialize null. Do not coerce numbers/booleans
    // into matching text or convert an arbitrary string to a boolean/coordinate.
    private static void optionalString(JsonObject value,String key) {
        JsonElement e=value.get(key);
        if(e!=null&&!e.isJsonNull()&&(!e.isJsonPrimitive()||!e.getAsJsonPrimitive().isString()))throw invalid();
    }
    private static void optionalBool(JsonObject value,String key) {
        JsonElement e=value.get(key);
        if(e!=null&&!e.isJsonNull()&&(!e.isJsonPrimitive()||!e.getAsJsonPrimitive().isBoolean()))throw invalid();
    }
    private static void integer(JsonElement e) {
        if(e==null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()
                || !e.toString().matches("-?(0|[1-9][0-9]{0,9})"))throw invalid();
        try { Integer.parseInt(e.toString()); } catch(NumberFormatException x) {throw invalid();}
    }
    private static void common(JsonObject value) {
        optionalString(value,"packageName");optionalString(value,"activityName");
    }

    static Map<String,Set<PackageWidgetDescription>> widgets(String value,Gson gson) {
        JsonObject root=object(parse(value));int count=0;
        for(Map.Entry<String,JsonElement> entry:root.entrySet()) {
            if(entry.getKey().isEmpty()||!entry.getValue().isJsonArray())throw invalid();
            for(JsonElement raw:entry.getValue().getAsJsonArray()) {
                if(++count>MAX_RULES)throw invalid();
                JsonObject w=object(raw);common(w);
                for(String field:new String[]{"className","idName","description","text"})optionalString(w,field);
                optionalBool(w,"clickable");optionalBool(w,"onlyClick");
                JsonElement b=w.get("position");
                if(b!=null&&!b.isJsonNull()) {
                    JsonObject bounds=object(b);
                    for(String field:new String[]{"left","top","right","bottom"})integer(bounds.get(field));
                }
            }
        }
        return gson.fromJson(root,new TypeToken<TreeMap<String,Set<PackageWidgetDescription>>>(){}.getType());
    }

    static Map<String,PackagePositionDescription> positions(String value,Gson gson) {
        JsonObject root=object(parse(value));
        if(root.size()>MAX_RULES)throw invalid();
        for(Map.Entry<String,JsonElement> entry:root.entrySet()) {
            if(entry.getKey().isEmpty())throw invalid();
            JsonObject point=object(entry.getValue());common(point);
            // A missing coordinate must not silently become zero.
            integer(point.get("x"));integer(point.get("y"));
        }
        return gson.fromJson(root,new TypeToken<TreeMap<String,PackagePositionDescription>>(){}.getType());
    }

    static List<String> keywords(String value) {
        JsonElement data=parse(value);
        if(!data.isJsonArray()||data.getAsJsonArray().size()>MAX_RULES)throw invalid();
        List<String> cleaned=new ArrayList<>();
        for(JsonElement raw:data.getAsJsonArray()) {
            if(raw.isJsonNull())continue;
            if(!raw.isJsonPrimitive()||!raw.getAsJsonPrimitive().isString())throw invalid();
            String word=SkipAdRules.stripInvisibleChars(raw.getAsString()).trim();
            if(!word.isEmpty()&&!cleaned.contains(word))cleaned.add(word);
        }
        return Collections.unmodifiableList(cleaned);
    }
}
