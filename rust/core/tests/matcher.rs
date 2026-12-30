use touchhelper_core::matcher::{Bounds, Keywords, WidgetRule, Widgets};

#[test]
fn rule_priority_precedes_label_priority() {
    let keys = Keywords::compile(&[None, Some(""), Some("跳过"), Some("Skip")]);
    assert_eq!(keys.find(Some("SKIP"), Some("跳过"), None), Some(2));
    assert_eq!(keys.find(Some("SKIP"), None, None), Some(3));
    assert_eq!(keys.find(None, Some(""), None), None);
}

#[test]
fn separators_invisibles_exclusion_and_length() {
    let keys = Keywords::compile(&[Some("跳过")]);
    for label in ["跳·过", "跳　过", "跳\u{200b}过", "（跳/过）", "跳过 5s"] {
        assert_eq!(
            keys.find(Some(label), None, Some("开屏跳过")),
            Some(0),
            "{label}"
        );
    }
    for label in ["开屏跳过", "很长的资讯文字跳过", "跳\u{85}过"] {
        assert_eq!(
            keys.find(Some(label), None, Some("开屏跳过")),
            None,
            "{label}"
        );
    }
    assert_eq!(keys.find(Some("跳过😀😀😀"), None, None), Some(0));
    assert_eq!(keys.find(Some("跳过😀😀😀😀"), None, None), None);
}

#[test]
fn java_simple_case_not_full_unicode_casefold() {
    for (key, text) in [
        ("i", "İ"),
        ("i", "ı"),
        ("Σ", "ς"),
        ("k", "K"),
        ("s", "ſ"),
        ("𐐀", "𐐨"),
        ("ß", "ẞ"),
    ] {
        assert_eq!(
            Keywords::compile(&[Some(key)]).find(Some(text), None, None),
            Some(0)
        );
    }
    assert_eq!(
        Keywords::compile(&[Some("ß")]).find(Some("SS"), None, None),
        None
    );
    assert_eq!(
        Keywords::compile(&[Some("skip")]).find(Some("SKIP"), None, Some("sKiP")),
        None
    );
}

#[test]
fn invisible_only_v1_quirk_is_preserved_not_expanded() {
    let keys = Keywords::compile(&[Some("\u{200d}")]);
    assert_eq!(keys.find(Some("yes"), None, None), Some(0));
    assert_eq!(keys.find(Some("abcdefgh"), None, None), None);
    assert_eq!(keys.find(None, None, None), None);
}

#[test]
fn composite_has_original_join_semantics() {
    let keys = Keywords::compile(&[Some("跳过")]);
    assert_eq!(
        keys.find_composite(&[Some("跳"), Some("过"), Some("5s")], None),
        Some(0)
    );
    assert_eq!(keys.find_composite(&[Some("跳过")], None), None);
    assert_eq!(keys.find_composite(&[None, Some("跳过")], None), Some(0));
}

#[test]
fn widget_priority_across_exact_and_substring_indexes() {
    let b = Bounds {
        left: 1,
        top: 2,
        right: 3,
        bottom: 4,
    };
    let rules = Widgets::compile(vec![
        None,
        Some(WidgetRule {
            text: Some("skip".into()),
            ..WidgetRule::default()
        }),
        Some(WidgetRule {
            id: Some("id".into()),
            ..WidgetRule::default()
        }),
        Some(WidgetRule {
            bounds: Some(b),
            ..WidgetRule::default()
        }),
        Some(WidgetRule {
            id: Some("id".into()),
            ..WidgetRule::default()
        }),
    ]);
    assert_eq!(rules.find(b, Some("id"), None, Some("skip ad")), Some(1));
    assert_eq!(rules.find(b, Some("id"), None, Some("SKIP")), Some(2));
    assert_eq!(rules.find(b, None, None, None), Some(3));
    assert_eq!(rules.find(Bounds::default(), Some("ID"), None, None), None);
}

#[test]
fn widget_empty_and_invalid_fields_never_match() {
    let rules = Widgets::compile(vec![Some(WidgetRule {
        bounds: Some(Bounds::default()),
        id: Some(String::new()),
        description: Some(String::new()),
        text: Some(String::new()),
        gesture_only: false,
    })]);
    assert_eq!(
        rules.find(Bounds::default(), Some(""), Some(""), Some("")),
        None
    );
}

#[test]
fn composite_constraints_are_exact_and_overflow_safe() {
    let b = Bounds {
        left: 0,
        top: 0,
        right: 70,
        bottom: 25,
    };
    assert!(b.fits_composite(100, 100));
    assert!(!Bounds { right: 71, ..b }.fits_composite(100, 100));
    assert!(!Bounds { bottom: 26, ..b }.fits_composite(100, 100));
    assert!(!Bounds {
        left: i32::MIN,
        right: i32::MAX,
        ..b
    }
    .fits_composite(100, 100));
}

#[test]
fn runtime_profile_supports_art_separator_and_utf16_case_semantics() {
    use touchhelper_core::matcher::KeywordProfile;
    let profile = KeywordProfile::runtime(vec![(0x212a, 0x6b)], vec![0x20, 0x85]).unwrap();
    let keys = Keywords::compile_profile(&[Some("𐐀"), Some("𐐨"), Some("ab"), Some("k")], profile);
    assert_eq!(keys.find(Some("𐐨"), None, None), Some(1));
    assert_eq!(keys.find(Some("a\u{85}b"), None, None), Some(2));
    assert_eq!(keys.find(Some("K"), None, None), Some(3));
    assert!(KeywordProfile::runtime(vec![(0x212a, 0x6b), (0x130, 0x69)], vec![]).is_none());
    assert!(KeywordProfile::runtime(vec![(0x110000, 0x61)], vec![]).is_none());
}
