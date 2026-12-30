use std::{env, fs};
use touchhelper_core::matcher::{Bounds, Keywords, WidgetRule, Widgets};

fn decode(value: &str) -> Option<String> {
    if value == "-" {
        return None;
    }
    assert_eq!(value.len() % 2, 0);
    let bytes = (0..value.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&value[i..i + 2], 16).unwrap())
        .collect();
    Some(String::from_utf8(bytes).unwrap())
}

fn list(values: &str, size: Option<usize>) -> Vec<Option<String>> {
    if size == Some(0) {
        assert!(values.is_empty());
        return vec![];
    }
    values.split(',').map(decode).collect()
}

fn bounds(value: &str) -> Option<Bounds> {
    if value == "-" {
        return None;
    }
    let v: Vec<i32> = value.split(',').map(|s| s.parse().unwrap()).collect();
    Some(Bounds {
        left: v[0],
        top: v[1],
        right: v[2],
        bottom: v[3],
    })
}

fn main() {
    let path = env::args_os().nth(1).expect("path to Java oracle TSV");
    let source = fs::read_to_string(path).unwrap();
    let mut totals = [0usize; 3];
    for (line, row) in source.lines().enumerate() {
        let fields: Vec<_> = row.split('\t').collect();
        let (kind, actual) = match fields[0] {
            "K" => {
                let words = list(fields[1], None);
                let words: Vec<_> = words.iter().map(|s| s.as_deref()).collect();
                let keys = Keywords::compile(&words);
                (
                    0,
                    keys.find(
                        decode(fields[2]).as_deref(),
                        decode(fields[3]).as_deref(),
                        decode(fields[4]).as_deref(),
                    ),
                )
            }
            "C" => {
                let words = list(fields[1], None);
                let words: Vec<_> = words.iter().map(|s| s.as_deref()).collect();
                let children = list(fields[2], Some(fields[3].parse().unwrap()));
                let children: Vec<_> = children.iter().map(|s| s.as_deref()).collect();
                (
                    1,
                    Keywords::compile(&words)
                        .find_composite(&children, decode(fields[4]).as_deref()),
                )
            }
            "W" => {
                let rules = fields[1]
                    .split(';')
                    .map(|s| {
                        if s == "-" {
                            return None;
                        }
                        let parts: Vec<_> = s.split(':').collect();
                        Some(WidgetRule {
                            bounds: bounds(parts[0]),
                            id: decode(parts[1]),
                            description: decode(parts[2]),
                            text: decode(parts[3]),
                            gesture_only: false,
                        })
                    })
                    .collect();
                (
                    2,
                    Widgets::compile(rules).find(
                        bounds(fields[2]).unwrap(),
                        decode(fields[3]).as_deref(),
                        decode(fields[4]).as_deref(),
                        decode(fields[5]).as_deref(),
                    ),
                )
            }
            _ => panic!("unknown case at {}", line + 1),
        };
        totals[kind] += 1;
        let expected: i64 = fields.last().unwrap().parse().unwrap();
        let actual = actual.map_or(-1, |i| i as i64);
        assert_eq!(
            expected,
            actual,
            "Java/Rust mismatch at line {}: {}",
            line + 1,
            row
        );
    }
    assert!(totals[0] > 14_000);
    assert_eq!(totals[1..], [4000, 12000]);
    println!(
        "Java/Rust parity: keyword {}, composite {}, widget {} ({} total), no mismatches",
        totals[0],
        totals[1],
        totals[2],
        totals.iter().sum::<usize>()
    );
}
