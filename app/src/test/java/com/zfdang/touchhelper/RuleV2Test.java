package com.zfdang.touchhelper;

import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class RuleV2Test {
    static String field(String name,String op,String value){return "{\"field\":\""+name+"\",\"op\":\""+op+"\",\"value\":\""+value+"\"}";}
    static String rule(String id,int priority,String selector){return "{\"id\":\""+id+"\",\"package\":\"test.app\",\"priority\":"+priority+",\"selector\":"+selector+"}";}
    static String rules(String... r){return "{\"schema\":2,\"rules\":["+String.join(",",r)+"]}";}
    private final RuleV2.Node node=new RuleV2.Node("target","Skip 4","ad","Button",1,2,3,4,null);
    @Test public void deterministicPriorityAndScope(){
        String a=rule("b",10,field("id","exact","target")),b=rule("a",10,field("text","contains","Skip"));
        assertEquals("a",RuleV2.compile(rules(a,b)).match("test.app","Activity",node).id);
        assertNull(RuleV2.compile(rules(a,b)).match("other.app","Activity",node));
        assertEquals("b",RuleV2.compile(rules(rule("b",11,field("id","exact","target")),b)).match("test.app","Activity",node).id);
    }
    @Test public void booleanAndRestrictedRegex(){
        String p="{\"all\":["+field("id","exact","target")+",{\"not\":"+field("description","exact","payment")+"},"+field("text","regex","^Skip .*") +"]}";
        assertNotNull(RuleV2.compile(rules(rule("x",1,p))).match("test.app","",node));
        assertThrows(IllegalArgumentException.class,()->RuleV2.compile(rules(rule("x",1,field("text","regex","(a+)+")))));
        assertThrows(IllegalArgumentException.class,()->RuleV2.compile(rules(rule("x",1,"{\"not\":"+field("id","exact","x")+"}"))));
        assertThrows(IllegalArgumentException.class,()->RuleV2.compile(rules(rule("x",1,"{\"any\":["+field("id","exact","target")+",{\"not\":"+field("id","exact","x")+"}]}"))));
    }
    @Test public void schemaAndBudgetReject(){
        assertThrows(IllegalArgumentException.class,()->RuleV2.compile("{\"schema\":2,\"schema\":2,\"rules\":[]}"));
        assertThrows(IllegalArgumentException.class,()->RuleV2.compile("{\"schema\":1,\"rules\":[]}"));
        assertThrows(IllegalArgumentException.class,()->RuleV2.compile("{\"schema\":2,\"rules\":[],\"extra\":1}"));
        String a=rule("a",0,field("id","exact","target"));
        assertThrows(IllegalArgumentException.class,()->RuleV2.compile(rules(a,a)));
        assertThrows(IllegalArgumentException.class,()->RuleV2.compile(rules(rule("b",0,field("text","contains","\u200b")))));
        assertThrows(IllegalArgumentException.class,()->RuleV2.compile(new String(new char[RuleV2.MAX_JSON+1])));
    }
    @Test public void legacyPreviewAndRollbackExact(){
        String v1="{\"test.app\":[{\"idName\":\"target\",\"description\":\"\",\"text\":\"\",\"onlyClick\":false},{\"idName\":\"\"}]}";
        RuleV2.Preview p=RuleV2.previewWidgets(v1);
        assertEquals(v1,p.rollbackV1);assertEquals(1,p.diagnostics.size());
        assertNotNull(RuleV2.compile(p.v2).match("test.app","",node));
    }
    @Test public void activeKeywordsRejectInvisibleAndSeparators(){
        assertEquals(Collections.singletonList("Skip"),M4Rules.keywords(Arrays.asList(null,"","\u200b","   ","Skip")));
    }
}
