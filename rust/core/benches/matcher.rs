use std::{hint::black_box, time::Instant};
use touchhelper_core::matcher::{Bounds, Keywords, WidgetRule, Widgets};

const NODES: usize = 256;
const WARMUP: usize = 20;
const SAMPLES: usize = 50;
const SKIP: &str = "跳过";
const EXCLUDED: &str = "开屏跳过";

fn measure(kind: &str, rules: usize, expected: usize, mut work: impl FnMut() -> usize) {
    for _ in 0..WARMUP {
        assert_eq!(black_box(work()), expected);
    }
    let mut durations = Vec::with_capacity(SAMPLES);
    for _ in 0..SAMPLES {
        let start = Instant::now();
        let hits = black_box(work());
        durations.push(start.elapsed().as_nanos());
        assert_eq!(hits, expected);
    }
    let mut sorted = durations.clone();
    sorted.sort_unstable();
    let p = |percent: usize| sorted[(percent * SAMPLES).div_ceil(100) - 1] as f64 / 1e6;
    println!("{{\"kind\":\"{}\",\"rules\":{},\"nodes\":{},\"hits\":{},\"warmup\":{},\"samples\":{},\"p50_ms\":{:.6},\"p95_ms\":{:.6},\"p99_ms\":{:.6},\"durations_ns\":{:?}}}",
             kind, rules, NODES, expected, WARMUP, SAMPLES, p(50), p(95), p(99), durations);
}

fn main() {
    let labels: Vec<(Option<String>, Option<&str>)> = (0..NODES)
        .map(|i| match i % 16 {
            0 => (Some(format!("{SKIP} 5s")), None),
            1 => (None, Some("跳·过")),
            2 => (Some("跳\u{200b}过".into()), None),
            3 => (
                Some(format!("very long informational label {SKIP} no action")),
                None,
            ),
            4 => (Some(EXCLUDED.into()), None),
            5 => (None, None),
            _ => (Some(format!("synthetic item {i}")), None),
        })
        .collect();
    for count in [1, 8, 32, 128] {
        let mut words: Vec<String> = (0..count - 1).map(|i| format!("zz_decoy_{i}")).collect();
        words.push(SKIP.into());
        let rules: Vec<_> = words.iter().map(|s| Some(s.as_str())).collect();
        let keys = Keywords::compile(&rules);
        measure("keyword", count, 48, || {
            let mut hits = 0;
            for (text, description) in black_box(&labels) {
                if let Some(index) =
                    black_box(&keys).find(text.as_deref(), *description, Some(EXCLUDED))
                {
                    assert_eq!(index, count - 1);
                    hits += 1;
                }
            }
            hits
        });
    }
    let ids: Vec<String> = (0..NODES)
        .map(|i| {
            if i % 16 == 0 {
                "synthetic:id/skip".into()
            } else {
                format!("synthetic:id/item_{i}")
            }
        })
        .collect();
    for count in [1, 16, 128, 1024] {
        let rules = (0..count)
            .map(|i| {
                let id = if i == count - 1 {
                    "synthetic:id/skip".into()
                } else {
                    format!("synthetic:id/decoy_{i}")
                };
                Some(WidgetRule {
                    id: Some(id),
                    ..WidgetRule::default()
                })
            })
            .collect();
        let widgets = Widgets::compile(rules);
        // Same query and rules as Java. Unlike Java M1's linear scan, exact indexes are compiled once.
        measure("widget_id", count, 16, || {
            let mut hits = 0;
            let bounds = Bounds {
                left: 0,
                top: 0,
                right: 10,
                bottom: 10,
            };
            for id in black_box(&ids) {
                if let Some(index) = black_box(&widgets).find(bounds, Some(id), None, None) {
                    assert_eq!(index, count - 1);
                    hits += 1;
                }
            }
            hits
        });
    }
}
