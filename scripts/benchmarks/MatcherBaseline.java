package com.zfdang.touchhelper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.IntSupplier;

/** Synthetic host-side benchmark of the real upstream matcher, not Android IPC or app UX. */
public final class MatcherBaseline {
    private static final int NODES = 256;
    private static final int WARMUP = 20;
    private static final int SAMPLES = 50;
    private static final String SKIP = "\u8df3\u8fc7";
    private static final String EXCLUDED = "\u5f00\u5c4f\u8df3\u8fc7";
    private static volatile int sink;

    record Label(String text, String description) { }

    private static List<Label> fixture() {
        var labels = new ArrayList<Label>(NODES);
        for (int i = 0; i < NODES; i++) {
            labels.add(switch (i % 16) {
                case 0 -> new Label(SKIP + " 5s", null);
                case 1 -> new Label(null, "\u8df3\u00b7\u8fc7");
                case 2 -> new Label("\u8df3\u200b\u8fc7", null);
                case 3 -> new Label("very long informational label " + SKIP + " no action", null);
                case 4 -> new Label(EXCLUDED, null);
                case 5 -> new Label(null, null);
                default -> new Label("synthetic item " + i, null);
            });
        }
        return List.copyOf(labels);
    }

    private static IntSupplier keywordBatch(int count) {
        var keys = new ArrayList<String>(count);
        for (int i = 0; i < count - 1; i++) keys.add("zz_decoy_" + i);
        keys.add(SKIP); // same hit distribution, real keyword last
        var matcher = new JavaRuleEvaluator().compileKeywords(keys);
        var labels = fixture();
        return () -> {
            int hits = 0;
            for (Label label : labels) {
                String hit = matcher.findKeyword(label.text(), label.description(), EXCLUDED);
                if (hit != null) {
                    if (!SKIP.equals(hit)) throw new AssertionError("Unexpected keyword");
                    hits++;
                }
            }
            return hits;
        };
    }

    private static IntSupplier widgetBatch(int count) {
        var rules = new ArrayList<PackageWidgetDescription>(count);
        for (int i = 0; i < count; i++) {
            String id = i == count - 1 ? "synthetic:id/skip" : "synthetic:id/decoy_" + i;
            // null bounds avoid calling android.jar platform stubs on the host.
            rules.add(new PackageWidgetDescription("synthetic", "", "", id,
                    "", "", null, true, false));
        }
        String[] ids = new String[NODES];
        for (int i = 0; i < ids.length; i++) ids[i] = i % 16 == 0 ? "synthetic:id/skip" : "synthetic:id/item_" + i;
        return () -> {
            int hits = 0;
            for (String id : ids) {
                var match = SkipAdRules.findWidget(0, 0, 10, 10, id, null, null, rules);
                if (match != null) {
                    if (!"synthetic:id/skip".equals(match.idName)) throw new AssertionError("Unexpected widget");
                    hits++;
                }
            }
            return hits;
        };
    }

    private static double percentile(long[] sorted, double p) {
        return sorted[Math.max(0, (int) Math.ceil(p * sorted.length) - 1)] / 1_000_000.0;
    }

    private static void measure(String kind, int rules, int expected, IntSupplier work) {
        for (int i = 0; i < WARMUP; i++) {
            int hits = work.getAsInt();
            if (hits != expected) throw new AssertionError(kind + " warmup hits: " + hits);
            sink = hits;
        }
        long[] durations = new long[SAMPLES];
        for (int i = 0; i < SAMPLES; i++) {
            long start = System.nanoTime();
            int hits = work.getAsInt();
            durations[i] = System.nanoTime() - start;
            if (hits != expected) throw new AssertionError(kind + " hits: " + hits);
            sink = hits;
        }
        long[] originalDurations = durations.clone();
        Arrays.sort(durations);
        System.out.printf(Locale.ROOT,
                "{\"kind\":\"%s\",\"rules\":%d,\"nodes\":%d,\"hits\":%d,\"warmup\":%d,\"samples\":%d,\"p50_ms\":%.6f,\"p95_ms\":%.6f,\"p99_ms\":%.6f,\"p50_ns_per_node\":%.1f,\"durations_ns\":%s}%n",
                kind, rules, NODES, expected, WARMUP, SAMPLES,
                percentile(durations, .50), percentile(durations, .95), percentile(durations, .99),
                percentile(durations, .50) * 1_000_000 / NODES, Arrays.toString(originalDurations));
    }

    public static void main(String[] args) {
        for (int count : new int[] {1, 8, 32, 128}) measure("keyword", count, 48, keywordBatch(count));
        for (int count : new int[] {1, 16, 128, 1024}) measure("widget_id", count, 16, widgetBatch(count));
    }
}
