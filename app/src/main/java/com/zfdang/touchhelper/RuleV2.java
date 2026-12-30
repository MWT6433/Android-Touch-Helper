package com.zfdang.touchhelper;

import com.google.gson.*;
import java.util.*;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.StringReader;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** Bounded, opt-in V2 configuration compiler and migration preview. Never writes Settings.
 * V2 execution is not enabled: the active pilot still uses the reviewed V1 snapshot.
 */
final class RuleV2 {
    static final int MAX_JSON=1024*1024, MAX_RULES=4096, MAX_DEPTH=8, MAX_TERMS=256, MAX_STRING=1024;
    interface Selector { boolean matches(Node n); }
    static final class Node {
        final String id,text,description,className;
        final int left,top,right,bottom;
        final List<Node> ancestors;
        Node(String id,String text,String description,String className,int left,int top,int right,int bottom,List<Node> ancestors) {
            this.id=id;this.text=text;this.description=description;this.className=className;
            this.left=left;this.top=top;this.right=right;this.bottom=bottom;
            this.ancestors=ancestors==null?Collections.emptyList():Collections.unmodifiableList(new ArrayList<>(ancestors));
        }
        String field(String field) {
            switch(field){case "id":return id;case "text":return text;case "description":return description;case "class":return className;default:throw bad("field");}
        }
    }
    static final class Rule {
        final String id,pkg,activity;
        final int priority;
        final boolean gestureOnly;
        final Selector selector;
        Rule(String id,String pkg,String activity,int priority,boolean gestureOnly,Selector selector) {
            this.id=id;this.pkg=pkg;this.activity=activity;this.priority=priority;this.gestureOnly=gestureOnly;this.selector=selector;
        }
        boolean matches(String pkg,String activity,Node node) {
            return this.pkg.equals(pkg)&&(this.activity==null||this.activity.equals(activity))&&selector.matches(node);
        }
    }
    static final class Snapshot {
        final List<Rule> rules;
        Snapshot(List<Rule> rules){this.rules=Collections.unmodifiableList(new ArrayList<>(rules));}
        Rule match(String pkg,String activity,Node n) {
            for(Rule rule:rules)if(rule.matches(pkg,activity,n))return rule;
            return null;
        }
    }
    private static IllegalArgumentException bad(String message){return new IllegalArgumentException("V2 "+message);}
    private static JsonObject object(JsonElement e){if(e==null||!e.isJsonObject())throw bad("expected object");return e.getAsJsonObject();}
    private static void keys(JsonObject o,String... allowed) {
        Set<String> set=new HashSet<>(Arrays.asList(allowed));
        for(String key:o.keySet())if(!set.contains(key))throw bad("unknown field: "+key);
    }
    private static String string(JsonObject o,String field,boolean optional) {
        JsonElement e=o.get(field);
        if(e==null&&optional)return null;
        if(e==null||!e.isJsonPrimitive()||!e.getAsJsonPrimitive().isString())throw bad("expected string: "+field);
        String s=e.getAsString();
        if(s.isEmpty()||s.length()>MAX_STRING)throw bad("empty/long string: "+field);
        return s;
    }
    private static int integer(JsonElement e) {
        if(e==null||!e.isJsonPrimitive()||!e.getAsJsonPrimitive().isNumber()||!e.toString().matches("-?(0|[1-9][0-9]{0,9})"))throw bad("expected integer");
        try{return Integer.parseInt(e.toString());}catch(NumberFormatException x){throw bad("integer out of range");}
    }
    private static boolean bool(JsonObject o,String field) {
        JsonElement e=o.get(field);if(e==null)return false;
        if(!e.isJsonPrimitive()||!e.getAsJsonPrimitive().isBoolean())throw bad("expected boolean");
        return e.getAsBoolean();
    }
    /** Bound nesting before Gson allocation; no recursive parser on an unchecked payload. */
    private static void budget(String json) {
        if(json==null||json.length()>MAX_JSON||json.getBytes(StandardCharsets.UTF_8).length>MAX_JSON)throw bad("file size");
        int depth=0;boolean quoted=false,escape=false;
        for(int i=0;i<json.length();i++) {
            char c=json.charAt(i);
            if(quoted){if(escape)escape=false;else if(c=='\\')escape=true;else if(c=='"')quoted=false;continue;}
            if(c=='"')quoted=true;
            else if(c=='{'||c=='['){if(++depth>MAX_DEPTH*2+4)throw bad("JSON nesting");}
            else if(c=='}'||c==']'){if(--depth<0)throw bad("JSON nesting");}
        }
        if(quoted||depth!=0)throw bad("unfinished JSON");
    }
    private static JsonElement parse(String json) {
        try(JsonReader r=new JsonReader(new StringReader(json))) {
            r.setStrictness(Strictness.STRICT);
            JsonElement result=read(r,0,new int[]{0});
            if(r.peek()!=JsonToken.END_DOCUMENT)throw bad("trailing JSON");
            return result;
        } catch(IOException|NumberFormatException e){throw bad("invalid JSON");}
    }
    private static JsonElement read(JsonReader r,int depth,int[] tokens)throws IOException {
        if(depth>MAX_DEPTH*2+4||++tokens[0]>180000)throw bad("JSON token budget");
        switch(r.peek()){
            case BEGIN_OBJECT:
                r.beginObject();JsonObject o=new JsonObject();
                while(r.hasNext()){String k=r.nextName();if(o.has(k))throw bad("duplicate key");o.add(k,read(r,depth+1,tokens));}
                r.endObject();return o;
            case BEGIN_ARRAY:
                r.beginArray();JsonArray a=new JsonArray();
                while(r.hasNext())a.add(read(r,depth+1,tokens));
                r.endArray();return a;
            case STRING:return new JsonPrimitive(r.nextString());
            case NUMBER:
                String raw=r.nextString();if(raw.length()>24)throw bad("number length");
                return new JsonPrimitive(new BigDecimal(raw));
            case BOOLEAN:return new JsonPrimitive(r.nextBoolean());
            case NULL:r.nextNull();return JsonNull.INSTANCE;
            default:throw bad("JSON token");
        }
    }
    static Snapshot compile(String json) {
        budget(json);
        JsonObject root;
        try {root=object(parse(json));}
        catch(JsonParseException e){throw bad("invalid JSON");}
        keys(root,"schema","rules");
        if(integer(root.get("schema"))!=2)throw bad("schema");
        JsonElement raw=root.get("rules");
        if(raw==null||!raw.isJsonArray()||raw.getAsJsonArray().size()>MAX_RULES)throw bad("rule count");
        List<Rule> rules=new ArrayList<>();Set<String> ids=new HashSet<>();
        int i=0;
        for(JsonElement item:raw.getAsJsonArray()) {
            try {
                JsonObject r=object(item);keys(r,"id","package","activity","priority","gestureOnly","selector");
                String id=string(r,"id",false),pkg=string(r,"package",false),activity=string(r,"activity",true);
                if(!pkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
                        ||!ids.add(id))throw bad("invalid package/duplicate id");
                int priority=integer(r.get("priority"));
                int[] terms={0};
                Selector selector=selector(r.get("selector"),0,terms);
                if(!positive(r.get("selector")))throw bad("selector needs positive predicate");
                rules.add(new Rule(id,pkg,activity,priority,bool(r,"gestureOnly"),selector));
            } catch(RuntimeException e){throw bad("rule "+i+": "+e.getMessage());}
            i++;
        }
        rules.sort(Comparator.comparingInt((Rule r)->r.priority).reversed().thenComparing(r->r.id));
        return new Snapshot(rules);
    }
    /** All branches of an OR must have a positive anchor; NOT alone may not authorize a click. */
    private static boolean positive(JsonElement raw) {
        JsonObject o=object(raw);
        if(o.has("not"))return false;
        if(o.has("all")){for(JsonElement e:o.getAsJsonArray("all"))if(positive(e))return true;return false;}
        if(o.has("any")){for(JsonElement e:o.getAsJsonArray("any"))if(!positive(e))return false;return true;}
        if(o.has("ancestor"))return false;
        return true;
    }
    private static Selector selector(JsonElement raw,int depth,int[] terms) {
        if(depth>=MAX_DEPTH||++terms[0]>MAX_TERMS)throw bad("selector budget");
        JsonObject o=object(raw);
        for(String branch:Arrays.asList("all","any","not","ancestor"))if(o.has(branch)){
            keys(o,branch);
            if(branch.equals("not")){Selector child=selector(o.get(branch),depth+1,terms);return n->!child.matches(n);}
            if(branch.equals("ancestor")){
                Selector child=selector(o.get(branch),depth+1,terms);
                return n->{for(int i=0;i<Math.min(n.ancestors.size(),5);i++)if(child.matches(n.ancestors.get(i)))return true;return false;};
            }
            JsonElement e=o.get(branch);
            if(!e.isJsonArray()||e.getAsJsonArray().size()==0||e.getAsJsonArray().size()>32)throw bad("group size");
            List<Selector> children=new ArrayList<>();for(JsonElement c:e.getAsJsonArray())children.add(selector(c,depth+1,terms));
            return branch.equals("all")?n->{for(Selector c:children)if(!c.matches(n))return false;return true;}
                    :n->{for(Selector c:children)if(c.matches(n))return true;return false;};
        }
        if(o.has("bounds")){
            keys(o,"bounds");JsonElement e=o.get("bounds");
            if(!e.isJsonArray()||e.getAsJsonArray().size()!=4)throw bad("bounds");
            JsonArray a=e.getAsJsonArray();int l=integer(a.get(0)),t=integer(a.get(1)),r=integer(a.get(2)),b=integer(a.get(3));
            if(l<0||t<0||l>=r||t>=b)throw bad("invalid bounds");
            return n->n.left==l&&n.top==t&&n.right==r&&n.bottom==b;
        }
        keys(o,"field","op","value");
        String field=string(o,"field",false),op=string(o,"op",false),value=string(o,"value",false);
        if(!Arrays.asList("id","text","description","class").contains(field)
                ||SkipAdRules.normalizeSeparators(SkipAdRules.stripInvisibleChars(value)).isEmpty())throw bad("field/value");
        switch(op) {
            case "exact":return n->value.equals(n.field(field));
            case "contains":return n->n.field(field)!=null&&n.field(field).contains(value);
            case "regex":
                Pattern pattern=safeRegex(value);
                return n->{String text=n.field(field);return text!=null&&text.length()<=4096&&pattern.matcher(text).matches();};
            default:throw bad("operator");
        }
    }
    /** Deliberately restricted regex: literals, escapes for metacharacters, dot, at most
     * one dot-star, optional anchors. No groups, alternation, backrefs or nested repetition.
     */
    private static Pattern safeRegex(String value) {
        if(value.length()>128)throw bad("regex length");
        int wild=0,literals=0;
        for(int i=0;i<value.length();i++) {
            char c=value.charAt(i);
            if(c=='\\') {
                if(++i>=value.length()||"\\.[](){}*+?|^$".indexOf(value.charAt(i))<0)throw bad("regex escape");
                literals++;
            } else if(c=='.') {if(i+1<value.length()&&value.charAt(i+1)=='*'){if(++wild>1)throw bad("regex repetition");i++;}}
            else if((c=='^'&&i==0)||(c=='$'&&i==value.length()-1)){}
            else if("[](){}*+?|^$".indexOf(c)>=0)throw bad("unsupported regex");
            else literals++;
        }
        if(literals==0)throw bad("regex has no literal");
        return Pattern.compile(value);
    }
    static final class Preview {
        final String v2,rollbackV1;
        final List<String> diagnostics;
        Preview(String v2,String rollback,List<String> diagnostics){this.v2=v2;this.rollbackV1=rollback;this.diagnostics=Collections.unmodifiableList(new ArrayList<>(diagnostics));}
    }
    /** Original V1 JSON retained verbatim; widget OR mapping is preview only.
     * Keyword/global and coordinate V1 rules remain in V1 settings, never silently promoted.
     */
    static Preview previewWidgets(String original) {
        budget(original);
        JsonObject map=object(parse(original));
        JsonArray rules=new JsonArray();List<String> diagnostics=new ArrayList<>();
        int index=0;
        for(String pkg:new TreeSet<>(map.keySet())) {
            JsonElement list=map.get(pkg);
            if(!list.isJsonArray())throw bad("V1 package rules");
            for(JsonElement value:list.getAsJsonArray()) {
                if(++index>MAX_RULES)throw bad("V1 count");
                try {
                    JsonObject w=object(value);
                    JsonArray any=new JsonArray();
                    for(String field:Arrays.asList("idName","description","text")) {
                        JsonElement old=w.get(field);
                        String v=old==null||old.isJsonNull()?null:old.getAsString();
                        if(v!=null&&v.isEmpty())v=null;
                        if(v!=null)any.add(predicate(field.equals("idName")?"id":field,field.equals("idName")?"exact":"contains",v));
                    }
                    if(w.has("position")&&!w.get("position").isJsonNull()) {
                        JsonObject bounds=object(w.get("position"));JsonArray a=new JsonArray();
                        for(String k:Arrays.asList("left","top","right","bottom"))a.add(integer(bounds.get(k)));
                        if(a.get(0).getAsInt()>=0&&a.get(1).getAsInt()>=0&&a.get(2).getAsInt()>a.get(0).getAsInt()
                                &&a.get(3).getAsInt()>a.get(1).getAsInt()) {
                            JsonObject b=new JsonObject();b.add("bounds",a);any.add(b);
                        }
                    }
                    if(any.size()==0)throw bad("empty selector");
                    JsonObject rule=new JsonObject();rule.addProperty("id",String.format(Locale.ROOT,"v1-%04d",index));
                    rule.addProperty("package",pkg);
                    if(w.has("activityName")&&w.get("activityName").isJsonPrimitive()&&!w.get("activityName").getAsString().isEmpty())
                        rule.addProperty("activity",w.get("activityName").getAsString());
                    rule.addProperty("priority",0);rule.addProperty("gestureOnly",bool(w,"onlyClick"));
                    JsonObject group=new JsonObject();group.add("any",any);rule.add("selector",group);
                    JsonObject single=new JsonObject();single.addProperty("schema",2);JsonArray ra=new JsonArray();ra.add(rule);single.add("rules",ra);
                    compile(single.toString());rules.add(rule);
                } catch(RuntimeException e){diagnostics.add("V1 widget #"+index+": "+e.getMessage());}
            }
        }
        JsonObject out=new JsonObject();out.addProperty("schema",2);out.add("rules",rules);
        String json=out.toString();compile(json);return new Preview(json,original,diagnostics);
    }
    private static JsonObject predicate(String field,String op,String value) {
        JsonObject o=new JsonObject();o.addProperty("field",field);o.addProperty("op",op);o.addProperty("value",value);return o;
    }
}
