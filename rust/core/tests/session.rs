use touchhelper_core::{
    matcher::{Bounds, Keywords, WidgetRule, Widgets},
    session::*,
};

fn context(id: u64) -> Context {
    Context {
        session: id,
        package: "synthetic".into(),
        window: 1,
        foreground_generation: id,
        rule_version: 1,
    }
}
fn rules(widget: bool) -> Rules {
    Rules {
        version: 1,
        keywords: Keywords::compile(&[Some("跳过")]),
        widgets: Widgets::compile(if widget {
            vec![Some(WidgetRule {
                id: Some("target".into()),
                ..WidgetRule::default()
            })]
        } else {
            vec![]
        }),
        by_keyword: true,
        by_widget: widget,
    }
}
fn key(id: &str) -> ClickKey {
    ClickKey {
        class: "Button".into(),
        view_id: Some(id.into()),
        bounds: Bounds {
            left: 0,
            top: 0,
            right: 70,
            bottom: 25,
        },
    }
}
fn node<'a>(id: u64, key: &'a ClickKey, text: Option<&'a str>) -> Node<'a> {
    Node {
        id,
        key,
        text,
        description: None,
        child_count: 0,
        child_labels: &[],
        eligible: true,
    }
}
fn batch<'a>(nodes: &'a [Node<'a>], last: bool) -> Batch<'a> {
    Batch {
        nodes,
        last,
        screen_width: 100,
        screen_height: 100,
        excluded: Some("开屏跳过"),
    }
}
fn begin() -> (Engine, Context) {
    let mut e = Engine::default();
    let c = context(1);
    e.begin(c.clone(), 0, 10_000).unwrap();
    (e, c)
}
fn offer(e: &mut Engine, c: &Context, r: &Rules, id: u64, now: u64, node: Node<'_>) -> Candidate {
    e.evaluate_batch(c, now, r, id, batch(&[node], true))
        .unwrap()
        .candidate
        .unwrap()
}

#[test]
fn two_attempts_and_500ms_interval() {
    let (mut e, c) = begin();
    let r = rules(false);
    let k = key("skip");
    let first = offer(&mut e, &c, &r, 1, 0, node(1, &k, Some("跳过 5")));
    assert_eq!(e.phase(), Phase::Candidate);
    assert_eq!(e.confirm(&c, 0, first.ticket), Ok(Mode::AccessibilityFirst));
    assert_eq!(
        e.report(&c, 1, first.ticket, Outcome::Issued),
        Ok(ResultKind::Issued)
    );
    let mut forbidden = node(2, &k, Some("跳过 4"));
    assert!(e
        .evaluate_batch(&c, 500, &r, 2, batch(&[forbidden.clone()], true))
        .unwrap()
        .candidate
        .is_none());
    let second = offer(&mut e, &c, &r, 3, 501, forbidden.clone());
    assert_eq!(second.mode, Mode::GestureOnly);
    e.confirm(&c, 501, second.ticket).unwrap();
    assert_eq!(
        e.report(&c, 502, second.ticket, Outcome::Issued),
        Ok(ResultKind::Final)
    );
    forbidden.id = 3;
    assert!(e
        .evaluate_batch(&c, 2000, &r, 4, batch(&[forbidden], true))
        .unwrap()
        .candidate
        .is_none());
}

#[test]
fn widget_outranks_earlier_keyword_across_batches_and_refusal_resumes() {
    let (mut e, c) = begin();
    let r = rules(true);
    let skip = key("skip");
    let target = key("target");
    assert!(e
        .evaluate_batch(&c, 1, &r, 10, batch(&[node(1, &skip, Some("跳过"))], false))
        .unwrap()
        .candidate
        .is_none());
    let result = e
        .evaluate_batch(
            &c,
            2,
            &r,
            11,
            batch(
                &[node(2, &target, None), node(3, &skip, Some("跳过"))],
                true,
            ),
        )
        .unwrap();
    assert_eq!(result.consumed, 1);
    let w = result.candidate.unwrap();
    assert_eq!(w.matched, Match::Widget(0));
    e.reject(&c, 2, w.ticket).unwrap();
    let fallback = e
        .evaluate_batch(&c, 3, &r, 12, batch(&[node(3, &skip, Some("跳过"))], true))
        .unwrap()
        .candidate
        .unwrap();
    assert_eq!(fallback.matched, Match::Keyword(0));
    assert_eq!(
        fallback.node,
        NodeRef {
            session: 1,
            batch: 10,
            node: 1
        }
    );
}

#[test]
fn rejected_widget_can_match_keyword_on_same_node() {
    let (mut e, c) = begin();
    let r = rules(true);
    let target = key("target");
    let w = offer(&mut e, &c, &r, 1, 1, node(2, &target, Some("跳过")));
    e.confirm(&c, 1, w.ticket).unwrap();
    assert_eq!(
        e.report(&c, 2, w.ticket, Outcome::Refused),
        Ok(ResultKind::NotIssued)
    );
    let k = e
        .evaluate_batch(&c, 2, &r, 2, batch(&[], true))
        .unwrap()
        .candidate
        .unwrap();
    assert_eq!(k.matched, Match::Keyword(0));
    assert_eq!(k.node, w.node);
    assert_eq!(k.mode, Mode::AccessibilityFirst);
}

#[test]
fn no_widget_matches_defers_keyword_until_scan_end() {
    let (mut e, c) = begin();
    let r = rules(true);
    let k = key("skip");
    let a = e
        .evaluate_batch(&c, 1, &r, 1, batch(&[node(1, &k, Some("跳过"))], false))
        .unwrap();
    assert!(a.candidate.is_none());
    let b = e
        .evaluate_batch(&c, 2, &r, 2, batch(&[], true))
        .unwrap()
        .candidate
        .unwrap();
    assert_eq!(b.node.batch, 1);
}

#[test]
fn split_text_requires_small_container_and_two_child_labels() {
    let (mut e, c) = begin();
    let r = rules(false);
    let k = key("split");
    let mut n = node(1, &k, None);
    n.child_count = 2;
    n.child_labels = &[Some("跳"), Some("过")];
    let mut huge = k.clone();
    huge.bounds.right = 100;
    let mut wrong = n.clone();
    wrong.key = &huge;
    assert!(e
        .evaluate_batch(&c, 1, &r, 1, batch(&[wrong], true))
        .unwrap()
        .candidate
        .is_none());
    let result = offer(&mut e, &c, &r, 2, 2, n);
    assert_eq!(result.matched, Match::Composite(0));
}

#[test]
fn stale_context_window_rule_version_and_batch_are_refused() {
    let (mut e, c) = begin();
    let r = rules(false);
    let k = key("skip");
    let mut stale = c.clone();
    stale.window = 9;
    assert_eq!(
        e.evaluate_batch(&stale, 1, &r, 1, batch(&[node(1, &k, Some("跳过"))], true)),
        Err(Error::StaleContext)
    );
    let mut wrong = rules(false);
    wrong.version = 2;
    assert_eq!(
        e.evaluate_batch(&c, 1, &wrong, 1, batch(&[], true)),
        Err(Error::RulesChanged)
    );
    e.evaluate_batch(&c, 1, &r, 1, batch(&[], true)).unwrap();
    assert_eq!(
        e.evaluate_batch(&c, 1, &r, 1, batch(&[], true)),
        Err(Error::StaleBatch)
    );
    assert_eq!(
        e.evaluate_batch(&c, 0, &r, 2, batch(&[], true)),
        Err(Error::ClockReversed)
    );
}

#[test]
fn old_action_result_cannot_mutate_new_session() {
    let (mut e, c) = begin();
    let r = rules(false);
    let k = key("skip");
    let a = offer(&mut e, &c, &r, 1, 1, node(1, &k, Some("跳过")));
    e.confirm(&c, 1, a.ticket).unwrap();
    let mut newer = context(2);
    newer.window = 2;
    e.begin(newer.clone(), 2, 1000).unwrap();
    assert_eq!(
        e.report(&c, 3, a.ticket, Outcome::Issued),
        Err(Error::StaleContext)
    );
    let b = offer(&mut e, &newer, &r, 1, 3, node(1, &k, Some("跳过")));
    assert_ne!(a.ticket, b.ticket);
    assert_eq!(e.confirm(&newer, 3, a.ticket), Err(Error::StaleTicket));
    assert_eq!(e.confirm(&newer, 3, b.ticket), Ok(Mode::AccessibilityFirst));
    assert_eq!(
        e.report(&newer, 4, a.ticket, Outcome::Issued),
        Err(Error::StaleTicket)
    );
    assert_eq!(
        e.report(&newer, 4, b.ticket, Outcome::Issued),
        Ok(ResultKind::Issued)
    );
}

#[test]
fn expiry_and_cancel_invalidate_pending_decision() {
    let (mut e, c) = begin();
    let r = rules(false);
    let k = key("skip");
    let a = offer(&mut e, &c, &r, 1, 1, node(1, &k, Some("跳过")));
    assert_eq!(e.confirm(&c, 10_000, a.ticket), Err(Error::InvalidState));
    assert_eq!(e.phase(), Phase::Expired);
    assert_eq!(e.begin(c.clone(), 10_001, 20_000), Err(Error::StaleContext));
    let b = context(2);
    e.begin(b.clone(), 10_001, 20_000).unwrap();
    let a = offer(&mut e, &b, &r, 1, 10_002, node(1, &k, Some("跳过")));
    e.cancel(&b, 10_003).unwrap();
    assert_eq!(e.confirm(&b, 10_003, a.ticket), Err(Error::InvalidState));
    assert_eq!(e.phase(), Phase::Cancelled);
}

#[test]
fn refusal_does_not_count_as_attempt_and_tickets_are_not_reused() {
    let (mut e, c) = begin();
    let r = rules(false);
    let k = key("skip");
    let a = offer(&mut e, &c, &r, 1, 1, node(1, &k, Some("跳过")));
    e.confirm(&c, 1, a.ticket).unwrap();
    assert_eq!(
        e.report(&c, 2, a.ticket, Outcome::Refused),
        Ok(ResultKind::NotIssued)
    );
    let b = offer(&mut e, &c, &r, 2, 2, node(1, &k, Some("跳过")));
    assert_ne!(a.ticket, b.ticket);
    assert_eq!(b.mode, Mode::AccessibilityFirst);
}

#[test]
fn second_widget_attempt_disables_widgets_for_session_only() {
    let (mut e, c) = begin();
    let r = rules(true);
    let k = key("target");
    for (id, now) in [(1, 0), (2, 500)] {
        let a = offer(&mut e, &c, &r, id, now, node(1, &k, None));
        e.confirm(&c, now, a.ticket).unwrap();
        e.report(&c, now, a.ticket, Outcome::Issued).unwrap();
    }
    let different = ClickKey {
        class: "Other".into(),
        ..k.clone()
    };
    assert!(e
        .evaluate_batch(&c, 1000, &r, 3, batch(&[node(2, &different, None)], true))
        .unwrap()
        .candidate
        .is_none());
    let newer = context(2);
    e.begin(newer.clone(), 1000, 2000).unwrap();
    assert_eq!(
        offer(&mut e, &newer, &r, 1, 1000, node(2, &different, None)).matched,
        Match::Widget(0)
    );
}

#[test]
fn ineligible_nodes_and_oversized_batch_fail_closed() {
    let (mut e, c) = begin();
    let r = rules(false);
    let k = key("skip");
    let mut n = node(1, &k, Some("跳过"));
    n.eligible = false;
    assert!(e
        .evaluate_batch(&c, 1, &r, 1, batch(&[n.clone()], true))
        .unwrap()
        .candidate
        .is_none());
    let many = vec![n; 257];
    assert_eq!(
        e.evaluate_batch(&c, 2, &r, 2, batch(&many, true)),
        Err(Error::Limit)
    );
    assert_eq!(e.phase(), Phase::Cancelled);
}

#[test]
fn completion_is_terminal_and_double_report_is_refused() {
    let (mut e, c) = begin();
    let r = rules(false);
    let k = key("skip");
    let a = offer(&mut e, &c, &r, 1, 1, node(1, &k, Some("跳过")));
    assert_eq!(e.complete(&c, 1), Err(Error::InvalidState));
    e.confirm(&c, 1, a.ticket).unwrap();
    e.report(&c, 1, a.ticket, Outcome::Issued).unwrap();
    assert_eq!(
        e.report(&c, 1, a.ticket, Outcome::Issued),
        Err(Error::InvalidState)
    );
    e.complete(&c, 2).unwrap();
    assert_eq!(e.phase(), Phase::Completed);
    assert_eq!(e.tick(&c, 2), Err(Error::InvalidState));
}

#[test]
fn deterministic_replay_randomized_session_switches_and_stale_callbacks() {
    let mut seed = 0x1234_5678_9abc_def0u64;
    let mut rng = || {
        seed ^= seed << 13;
        seed ^= seed >> 7;
        seed ^= seed << 17;
        seed
    };
    let r = rules(false);
    let k = key("skip");
    let mut e = Engine::default();
    let mut previous: Option<(Context, u64)> = None;
    for i in 1..=5000u64 {
        let c = context(i);
        let now = i * 1000;
        e.begin(c.clone(), now, now + 900).unwrap();
        let a = offer(&mut e, &c, &r, 1, now, node(1, &k, Some("跳过")));
        if let Some((old, ticket)) = previous.take() {
            assert_eq!(
                e.report(&old, now, ticket, Outcome::Issued),
                Err(Error::StaleContext)
            );
            assert_eq!(e.confirm(&c, now, ticket), Err(Error::StaleTicket));
        }
        match rng() % 4 {
            0 => e.cancel(&c, now + 1).unwrap(),
            1 => {
                e.tick(&c, now + 900).unwrap_err();
                assert_eq!(e.phase(), Phase::Expired);
            }
            2 => {
                e.confirm(&c, now, a.ticket).unwrap();
                e.report(&c, now + 1, a.ticket, Outcome::Refused).unwrap();
            }
            _ => {
                e.confirm(&c, now, a.ticket).unwrap();
            } // delayed callback into next session
        }
        previous = Some((c, a.ticket));
    }
}

#[test]
fn randomized_batch_partition_preserves_bfs_and_widget_priority() {
    let mut seed = 0xf0e1_d2c3_b4a5_9687u64;
    let mut rand = || {
        seed ^= seed << 13;
        seed ^= seed >> 7;
        seed ^= seed << 17;
        seed
    };
    for case in 1..=2000u64 {
        let widget_enabled = rand() % 2 == 0;
        let r = rules(widget_enabled);
        let count = (rand() % 64 + 1) as usize;
        let specs: Vec<_> = (0..count)
            .map(|_| (rand() % 8 == 0, rand() % 7 == 0, rand() % 5 != 0))
            .collect();
        let keys: Vec<_> = specs
            .iter()
            .map(|(is_widget, _, _)| key(if *is_widget { "target" } else { "ordinary" }))
            .collect();
        let nodes: Vec<_> = specs
            .iter()
            .enumerate()
            .map(|(i, (_, is_keyword, eligible))| {
                let mut n = node(
                    i as u64,
                    &keys[i],
                    if *is_keyword {
                        Some("跳过")
                    } else {
                        Some("ordinary")
                    },
                );
                n.eligible = *eligible;
                n
            })
            .collect();
        let expected_widget = widget_enabled
            .then(|| specs.iter().position(|(w, _, eligible)| *w && *eligible))
            .flatten();
        let expected = expected_widget
            .map(|i| (i as u64, Match::Widget(0)))
            .or_else(|| {
                specs
                    .iter()
                    .position(|(_, k, eligible)| *k && *eligible)
                    .map(|i| (i as u64, Match::Keyword(0)))
            });
        let mut e = Engine::default();
        let c = context(case);
        e.begin(c.clone(), 0, 10000).unwrap();
        let mut pos = 0;
        let mut seq = 0;
        let mut actual = None;
        while pos < nodes.len() {
            let end = (pos + (rand() % 13 + 1) as usize).min(nodes.len());
            seq += 1;
            let d = e
                .evaluate_batch(
                    &c,
                    seq,
                    &r,
                    seq,
                    batch(&nodes[pos..end], end == nodes.len()),
                )
                .unwrap();
            if let Some(candidate) = d.candidate {
                actual = Some((candidate.node.node, candidate.matched));
                break;
            }
            assert_eq!(d.consumed, end - pos);
            pos = end;
        }
        assert_eq!(actual, expected, "partition replay case {case}");
    }
}

#[test]
fn only_click_rule_requests_gesture_on_first_attempt() {
    let (mut e, c) = begin();
    let k = key("target");
    let mut r = rules(true);
    r.widgets = Widgets::compile(vec![Some(WidgetRule {
        id: Some("target".into()),
        gesture_only: true,
        ..WidgetRule::default()
    })]);
    let a = offer(&mut e, &c, &r, 1, 1, node(1, &k, None));
    assert_eq!(e.confirm(&c, 1, a.ticket), Ok(Mode::GestureOnly));
}

#[test]
fn duplicate_node_token_cancels_scan() {
    let (mut e, c) = begin();
    let r = rules(false);
    let k = key("skip");
    let n = node(1, &k, Some("跳过"));
    assert_eq!(
        e.evaluate_batch(&c, 1, &r, 1, batch(&[n.clone(), n], true)),
        Err(Error::DuplicateNode)
    );
    assert_eq!(e.phase(), Phase::Cancelled);
}
