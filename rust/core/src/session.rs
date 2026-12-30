//! Deterministic session protocol for the future Android adapter.
//! Times are caller-provided monotonic milliseconds, never wall clock. No actual clicks.
use crate::matcher::{Bounds, Keywords, Widgets};
use std::collections::{HashMap, HashSet};

const MAX_BATCH: usize = 256;
const MAX_SCAN_NODES: usize = 65_536;
const MAX_TRACKED_KEYS: usize = 4096;
const RETRY_MS: u64 = 500;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Context {
    pub session: u64,
    pub package: String,
    pub window: i32,
    pub foreground_generation: u64,
    pub rule_version: u64,
}

#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct ClickKey {
    pub class: String,
    pub view_id: Option<String>,
    pub bounds: Bounds,
}

#[derive(Clone, Debug)]
pub struct Node<'a> {
    pub id: u64,
    pub key: &'a ClickKey,
    pub text: Option<&'a str>,
    pub description: Option<&'a str>,
    pub child_count: u32,
    /// Nonempty child text, or child description when text is missing, in tree order.
    pub child_labels: &'a [Option<&'a str>],
    /// Adapter policy: only candidates whose node currently belongs to the target.
    pub eligible: bool,
}

pub struct Rules {
    pub version: u64,
    pub keywords: Keywords,
    pub widgets: Widgets,
    pub by_keyword: bool,
    pub by_widget: bool,
}

/// Opaque node token is only valid within its originating batch and session.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct NodeRef {
    pub session: u64,
    pub batch: u64,
    pub node: u64,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Match {
    Widget(usize),
    Keyword(usize),
    Composite(usize),
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Mode {
    AccessibilityFirst,
    GestureOnly,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Candidate {
    pub ticket: u64,
    pub node: NodeRef,
    pub matched: Match,
    pub mode: Mode,
    key: ClickKey,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Phase {
    Idle,
    Scanning,
    Candidate,
    AwaitActionResult,
    Completed,
    Cancelled,
    Expired,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Error {
    StaleContext,
    StaleBatch,
    DuplicateNode,
    StaleTicket,
    ClockReversed,
    InvalidState,
    InvalidDeadline,
    RulesChanged,
    Limit,
}

#[derive(Debug, PartialEq, Eq)]
pub struct BatchDecision {
    pub consumed: usize,
    pub candidate: Option<Candidate>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Outcome {
    Issued,
    Refused,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ResultKind {
    NotIssued,
    Issued,
    Final,
}

#[derive(Clone, Copy)]
struct Attempt {
    count: u8,
    last_ms: u64,
}

pub struct Engine {
    context: Option<Context>,
    deadline: u64,
    last_now: u64,
    last_batch: Option<u64>,
    next_ticket: u64,
    phase: Phase,
    attempts: HashMap<ClickKey, Attempt>,
    widget_done: bool,
    scanned: usize,
    deferred_keyword: Option<Candidate>,
    current: Option<Candidate>,
}

impl Default for Engine {
    fn default() -> Self {
        Self {
            context: None,
            deadline: 0,
            last_now: 0,
            last_batch: None,
            next_ticket: 1,
            phase: Phase::Idle,
            attempts: HashMap::new(),
            widget_done: false,
            scanned: 0,
            deferred_keyword: None,
            current: None,
        }
    }
}

impl Engine {
    pub fn phase(&self) -> Phase {
        self.phase
    }

    /// Caller allocates monotonically increasing session IDs. Starting a new session invalidates
    /// every outstanding node reference and ticket from the previous session.
    pub fn begin(&mut self, context: Context, now: u64, deadline: u64) -> Result<(), Error> {
        if self
            .context
            .as_ref()
            .is_some_and(|old| context.session <= old.session)
        {
            return Err(Error::StaleContext);
        }
        if now < self.last_now {
            return Err(Error::ClockReversed);
        }
        if deadline <= now {
            return Err(Error::InvalidDeadline);
        }
        self.context = Some(context);
        self.deadline = deadline;
        self.last_now = now;
        self.last_batch = None;
        self.attempts.clear();
        self.widget_done = false;
        self.reset_scan();
        self.phase = Phase::Scanning;
        Ok(())
    }

    fn reset_scan(&mut self) {
        self.scanned = 0;
        self.deferred_keyword = None;
        self.current = None;
    }

    fn check(&mut self, context: &Context, now: u64) -> Result<(), Error> {
        if self.context.as_ref() != Some(context) {
            return Err(Error::StaleContext);
        }
        if now < self.last_now {
            return Err(Error::ClockReversed);
        }
        if matches!(
            self.phase,
            Phase::Idle | Phase::Cancelled | Phase::Completed | Phase::Expired
        ) {
            return Err(Error::InvalidState);
        }
        self.last_now = now;
        if now >= self.deadline {
            self.reset_scan();
            self.phase = Phase::Expired;
            return Err(Error::InvalidState);
        }
        Ok(())
    }

    fn can_offer(&self, key: &ClickKey, now: u64) -> bool {
        self.attempts
            .get(key)
            .map_or(self.attempts.len() < MAX_TRACKED_KEYS, |attempt| {
                attempt.count < 2 && now.saturating_sub(attempt.last_ms) >= RETRY_MS
            })
    }

    fn make_candidate(
        &mut self,
        context: &Context,
        batch: u64,
        node: &Node<'_>,
        matched: Match,
        gesture_only: bool,
    ) -> Result<Candidate, Error> {
        let ticket = self.next_ticket;
        self.next_ticket = ticket.checked_add(1).ok_or(Error::Limit)?;
        let retry = self.attempts.contains_key(node.key);
        Ok(Candidate {
            ticket,
            node: NodeRef {
                session: context.session,
                batch,
                node: node.id,
            },
            matched,
            mode: if gesture_only || retry {
                Mode::GestureOnly
            } else {
                Mode::AccessibilityFirst
            },
            key: node.key.clone(),
        })
    }

    fn offer(&mut self, candidate: Candidate, consumed: usize) -> BatchDecision {
        self.current = Some(candidate.clone());
        self.phase = Phase::Candidate;
        BatchDecision {
            consumed,
            candidate: Some(candidate),
        }
    }

    /// Nodes must be supplied in BFS order. Batch IDs strictly increase even across scans.
    /// If a widget is offered before the end, the caller retains the unconsumed suffix.
    /// On refusal, resume with that suffix in a *new* batch, including an empty final batch
    /// if necessary. On issuance, the current scan ends. Deferred keyword tokens must remain
    /// resolvable until scan completion; the adapter may refuse a lost/stale token.
    pub fn evaluate_batch(
        &mut self,
        context: &Context,
        now: u64,
        rules: &Rules,
        batch: u64,
        input: Batch<'_>,
    ) -> Result<BatchDecision, Error> {
        self.check(context, now)?;
        if self.phase != Phase::Scanning {
            return Err(Error::InvalidState);
        }
        if rules.version != context.rule_version {
            return Err(Error::RulesChanged);
        }
        if self.last_batch.is_some_and(|last| batch <= last) {
            return Err(Error::StaleBatch);
        }
        if input.nodes.len() > MAX_BATCH
            || self.scanned.saturating_add(input.nodes.len()) > MAX_SCAN_NODES
        {
            self.reset_scan();
            self.phase = Phase::Cancelled;
            return Err(Error::Limit);
        }
        // A batch-local token must unambiguously identify one candidate.
        let mut ids = HashSet::with_capacity(input.nodes.len());
        if input.nodes.iter().any(|node| !ids.insert(node.id)) {
            self.reset_scan();
            self.phase = Phase::Cancelled;
            return Err(Error::DuplicateNode);
        }
        self.last_batch = Some(batch);
        let widgets_active = rules.by_widget && !self.widget_done && !rules.widgets.is_empty();
        for (i, node) in input.nodes.iter().enumerate() {
            self.scanned += 1;
            if !node.eligible || !self.can_offer(node.key, now) {
                continue;
            }
            if rules.by_keyword && self.deferred_keyword.is_none() {
                let matched = rules
                    .keywords
                    .find(node.text, node.description, input.excluded)
                    .map(Match::Keyword)
                    .or_else(|| {
                        if (2..=5).contains(&node.child_count)
                            && node.child_labels.len() <= node.child_count as usize
                            && node
                                .child_labels
                                .iter()
                                .filter(|c| c.is_some_and(|s| !s.is_empty()))
                                .count()
                                >= 2
                            && node
                                .key
                                .bounds
                                .fits_composite(input.screen_width, input.screen_height)
                        {
                            rules
                                .keywords
                                .find_composite(node.child_labels, input.excluded)
                                .map(Match::Composite)
                        } else {
                            None
                        }
                    });
                if let Some(matched) = matched {
                    let candidate = self.make_candidate(context, batch, node, matched, false)?;
                    if !widgets_active {
                        return Ok(self.offer(candidate, i + 1));
                    }
                    self.deferred_keyword = Some(candidate);
                }
            }
            if widgets_active {
                if let Some(rule) = rules.widgets.find(
                    node.key.bounds,
                    node.key.view_id.as_deref(),
                    node.description,
                    node.text,
                ) {
                    let gesture_only = rules.widgets.rule(rule).expect("matched rule").gesture_only;
                    let candidate = self.make_candidate(
                        context,
                        batch,
                        node,
                        Match::Widget(rule),
                        gesture_only,
                    )?;
                    return Ok(self.offer(candidate, i + 1));
                }
            }
        }
        if input.last {
            if let Some(candidate) = self.deferred_keyword.take() {
                return Ok(self.offer(candidate, input.nodes.len()));
            }
            self.reset_scan();
        }
        Ok(BatchDecision {
            consumed: input.nodes.len(),
            candidate: None,
        })
    }

    /// Must be called only after Java has revalidated the live target, session, window,
    /// rule, geometry and click policy. A returned mode is not a direct click.
    pub fn confirm(&mut self, context: &Context, now: u64, ticket: u64) -> Result<Mode, Error> {
        self.check(context, now)?;
        if self.phase != Phase::Candidate {
            return Err(Error::InvalidState);
        }
        let current = self.current.as_ref().expect("candidate phase");
        if current.ticket != ticket {
            return Err(Error::StaleTicket);
        }
        self.phase = Phase::AwaitActionResult;
        Ok(current.mode)
    }

    pub fn reject(&mut self, context: &Context, now: u64, ticket: u64) -> Result<(), Error> {
        self.check(context, now)?;
        if self.phase != Phase::Candidate {
            return Err(Error::InvalidState);
        }
        if self.current.as_ref().expect("candidate phase").ticket != ticket {
            return Err(Error::StaleTicket);
        }
        let current = self.current.take().expect("candidate phase");
        if !matches!(current.matched, Match::Widget(_)) {
            self.reset_scan();
        }
        self.phase = Phase::Scanning;
        Ok(())
    }

    pub fn report(
        &mut self,
        context: &Context,
        now: u64,
        ticket: u64,
        outcome: Outcome,
    ) -> Result<ResultKind, Error> {
        self.check(context, now)?;
        if self.phase != Phase::AwaitActionResult {
            return Err(Error::InvalidState);
        }
        if self.current.as_ref().expect("await phase").ticket != ticket {
            return Err(Error::StaleTicket);
        }
        let current = self.current.take().expect("await phase");
        self.phase = Phase::Scanning;
        if outcome == Outcome::Refused {
            if !matches!(current.matched, Match::Widget(_)) {
                self.reset_scan();
            }
            return Ok(ResultKind::NotIssued);
        }
        let attempt = self.attempts.entry(current.key).or_insert(Attempt {
            count: 0,
            last_ms: now,
        });
        attempt.count += 1;
        attempt.last_ms = now;
        let exhausted = attempt.count >= 2;
        if exhausted && matches!(current.matched, Match::Widget(_)) {
            self.widget_done = true;
        }
        self.reset_scan();
        Ok(if exhausted {
            ResultKind::Final
        } else {
            ResultKind::Issued
        })
    }

    /// Discard unfinished traversal while retaining the per-session retry ledger.
    /// A confirmed action must first report its result or cancel the session.
    pub fn abandon_scan(&mut self, context: &Context, now: u64) -> Result<(), Error> {
        self.check(context, now)?;
        if self.phase != Phase::Scanning {
            return Err(Error::InvalidState);
        }
        self.reset_scan();
        Ok(())
    }

    pub fn cancel(&mut self, context: &Context, now: u64) -> Result<(), Error> {
        self.check(context, now)?;
        self.reset_scan();
        self.phase = Phase::Cancelled;
        Ok(())
    }

    pub fn complete(&mut self, context: &Context, now: u64) -> Result<(), Error> {
        self.check(context, now)?;
        if self.phase != Phase::Scanning {
            return Err(Error::InvalidState);
        }
        self.reset_scan();
        self.phase = Phase::Completed;
        Ok(())
    }

    /// Advance time without waiting for a node event.
    pub fn tick(&mut self, context: &Context, now: u64) -> Result<(), Error> {
        self.check(context, now)
    }
}

pub struct Batch<'a> {
    pub nodes: &'a [Node<'a>],
    pub last: bool,
    pub screen_width: u32,
    pub screen_height: u32,
    pub excluded: Option<&'a str>,
}
