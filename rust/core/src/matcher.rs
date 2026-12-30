use crate::java_fold::JAVA_FOLD;
use std::borrow::Cow;
use std::collections::HashMap;

const EXTRA: usize = 6;

fn invisible(c: char) -> bool {
    matches!(c, '\u{200b}'..='\u{200d}' | '\u{feff}')
}

// Java Pattern's default \\s (ASCII) plus Unicode general category Z and literal separators.
// In particular U+0085 is *not* a separator.
fn separator(c: char) -> bool {
    matches!(c, '\t'..='\r' | ' ' | '\u{a0}' | '\u{1680}' | '\u{2000}'..='\u{200a}'
        | '\u{2028}' | '\u{2029}' | '\u{202f}' | '\u{205f}' | '\u{3000}'
        | '·' | '-' | '_' | '|' | '/' | '•' | '[' | ']' | '(' | ')' | '（' | '）')
}

/// Pinned JDK 17 semantics for M2 by default, or a bounded runtime profile from Java/ART.
/// The JNI bridge validates this profile before compiling a rule snapshot; unsupported
/// runtime semantics must fall back to Java rather than silently changing a rule.
#[derive(Clone, Debug, Default)]
pub struct KeywordProfile {
    runtime_fold: Option<std::sync::Arc<[(u32, u32)]>>,
    runtime_separators: Option<std::sync::Arc<[u32]>>,
    ascii_separators: u128,
}

impl KeywordProfile {
    pub fn runtime(fold: Vec<(u32, u32)>, separators: Vec<u32>) -> Option<Self> {
        if fold.len() > 8192
            || separators.len() > 256
            || fold.windows(2).any(|w| w[0].0 >= w[1].0)
            || separators.windows(2).any(|w| w[0] >= w[1])
        {
            return None;
        }
        for &(from, to) in &fold {
            let (a, b) = (char::from_u32(from)?, char::from_u32(to)?);
            if from < 128
                || a == b
                || a.len_utf16() != b.len_utf16()
                || separators.binary_search(&from).is_ok() != separators.binary_search(&to).is_ok()
                || fold.binary_search_by_key(&to, |&(f, _)| f).is_ok()
            {
                return None;
            }
        }
        let mut ascii_separators = 0;
        for &c in &separators {
            char::from_u32(c)?;
            if c < 128 {
                ascii_separators |= 1u128 << c;
            }
        }
        Some(Self {
            runtime_fold: Some(fold.into()),
            runtime_separators: Some(separators.into()),
            ascii_separators,
        })
    }

    fn separator(&self, c: char) -> bool {
        if let Some(separators) = &self.runtime_separators {
            if c.is_ascii() {
                return self.ascii_separators & (1u128 << (c as u32)) != 0;
            }
            separators.binary_search(&(c as u32)).is_ok()
        } else {
            separator(c)
        }
    }

    fn fold(&self, c: char) -> char {
        if c.is_ascii() {
            return c.to_ascii_lowercase();
        }
        let table = self.runtime_fold.as_deref().unwrap_or(JAVA_FOLD);
        match table.binary_search_by_key(&(c as u32), |&(from, _)| from) {
            Ok(i) => char::from_u32(table[i].1).expect("validated scalar"),
            Err(_) => c,
        }
    }
}

fn normalize<'a>(
    value: &'a str,
    drop_invisible: bool,
    drop_separators: bool,
    profile: &KeywordProfile,
) -> Cow<'a, str> {
    let remove = |c| (drop_invisible && invisible(c)) || (drop_separators && profile.separator(c));
    if value.is_ascii() {
        if !value
            .bytes()
            .any(|b| b.is_ascii_uppercase() || remove(char::from(b)))
        {
            return Cow::Borrowed(value);
        }
        return Cow::Owned(
            value
                .chars()
                .filter(|&c| !remove(c))
                .map(|c| profile.fold(c))
                .collect(),
        );
    }
    if value.chars().all(|c| !remove(c) && profile.fold(c) == c) {
        return Cow::Borrowed(value);
    }
    Cow::Owned(
        value
            .chars()
            .filter(|&c| !remove(c))
            .map(|c| profile.fold(c))
            .collect(),
    )
}

fn utf16_len(s: &str) -> usize {
    if s.is_ascii() {
        s.len()
    } else {
        s.encode_utf16().count()
    }
}

#[derive(Debug, Clone)]
struct Word {
    index: usize,
    clean: String,
    clean_len: usize,
    compressed: String,
    compressed_len: usize,
}

#[derive(Debug, Clone, Default)]
pub struct Keywords {
    words: Vec<Word>,
    profile: KeywordProfile,
}

struct Label<'a> {
    clean: Cow<'a, str>,
    clean_len: usize,
    compressed: Option<(String, usize)>,
    excluded: bool,
}

impl<'a> Label<'a> {
    fn new(text: &'a str, excluded_folded: Option<&str>, profile: &KeywordProfile) -> Self {
        let clean = normalize(text, true, false, profile);
        let clean_len = utf16_len(&clean);
        let excluded = excluded_folded.is_some_and(|value| value == clean);
        Self {
            clean,
            clean_len,
            compressed: None,
            excluded,
        }
    }

    fn matches(&mut self, word: &Word, profile: &KeywordProfile) -> bool {
        if self.excluded {
            return false;
        }
        if self.clean_len <= word.clean_len.saturating_add(EXTRA)
            && self.clean.contains(&word.clean)
        {
            return true;
        }
        if word.compressed.is_empty() {
            return false;
        }
        let compressed = self.compressed.get_or_insert_with(|| {
            let value: String = self
                .clean
                .chars()
                .filter(|&c| !profile.separator(c))
                .collect();
            let len = utf16_len(&value);
            (value, len)
        });
        compressed.1 <= word.compressed_len.saturating_add(EXTRA)
            && compressed.0.contains(&word.compressed)
    }
}

impl Keywords {
    /// V1-compatible: preserves original input indices and precedence, skips null/empty
    /// entries, but intentionally does not change semantics of invisible-only keywords.
    pub fn compile(rules: &[Option<&str>]) -> Self {
        Self::compile_profile(rules, KeywordProfile::default())
    }
    pub fn compile_profile(rules: &[Option<&str>], profile: KeywordProfile) -> Self {
        let words = rules
            .iter()
            .enumerate()
            .filter_map(|(index, value)| {
                let value = value.filter(|s| !s.is_empty())?;
                let clean = normalize(value, true, false, &profile).into_owned();
                let compressed: String = clean.chars().filter(|&c| !profile.separator(c)).collect();
                Some(Word {
                    index,
                    clean_len: utf16_len(&clean),
                    compressed_len: utf16_len(&compressed),
                    clean,
                    compressed,
                })
            })
            .collect();
        Self { words, profile }
    }

    pub fn is_empty(&self) -> bool {
        self.words.is_empty()
    }

    pub fn find(
        &self,
        text: Option<&str>,
        description: Option<&str>,
        excluded: Option<&str>,
    ) -> Option<usize> {
        if self.is_empty() {
            return None;
        }
        let excluded = excluded.map(|s| normalize(s, false, false, &self.profile));
        let mut text = text
            .filter(|s| !s.is_empty())
            .map(|s| Label::new(s, excluded.as_deref(), &self.profile));
        let mut desc = description
            .filter(|s| !s.is_empty())
            .map(|s| Label::new(s, excluded.as_deref(), &self.profile));
        if text.is_none() && desc.is_none() {
            return None;
        }
        self.words
            .iter()
            .find(|rule| {
                text.as_mut()
                    .is_some_and(|label| label.matches(rule, &self.profile))
                    || desc
                        .as_mut()
                        .is_some_and(|label| label.matches(rule, &self.profile))
            })
            .map(|rule| rule.index)
    }

    pub fn find_composite(
        &self,
        children: &[Option<&str>],
        excluded: Option<&str>,
    ) -> Option<usize> {
        if children.len() < 2 || self.is_empty() {
            return None;
        }
        let joined: String = children.iter().flatten().copied().collect();
        self.find(Some(&joined), None, excluded)
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub struct Bounds {
    pub left: i32,
    pub top: i32,
    pub right: i32,
    pub bottom: i32,
}
impl Bounds {
    pub fn valid(self) -> bool {
        self.left < self.right && self.top < self.bottom
    }

    pub fn fits_composite(self, screen_width: u32, screen_height: u32) -> bool {
        let width = i64::from(self.right) - i64::from(self.left);
        let height = i64::from(self.bottom) - i64::from(self.top);
        self.valid()
            && width * 10 <= i64::from(screen_width) * 7
            && height * 4 <= i64::from(screen_height)
    }
}

#[derive(Clone, Debug, Default)]
pub struct WidgetRule {
    pub bounds: Option<Bounds>,
    pub id: Option<String>,
    pub description: Option<String>,
    pub text: Option<String>,
    pub gesture_only: bool,
}

#[derive(Debug, Default)]
pub struct Widgets {
    rules: Vec<Option<WidgetRule>>,
    by_bounds: HashMap<Bounds, usize>,
    by_id: HashMap<String, usize>,
    substring_rules: Vec<usize>,
}

fn set(value: Option<&str>) -> Option<&str> {
    value.filter(|s| !s.is_empty())
}

impl Widgets {
    pub fn compile(rules: Vec<Option<WidgetRule>>) -> Self {
        let mut result = Self {
            rules,
            ..Self::default()
        };
        for (i, rule) in result.rules.iter().enumerate() {
            if let Some(rule) = rule {
                if let Some(bounds) = rule.bounds.filter(|b| b.valid()) {
                    result.by_bounds.entry(bounds).or_insert(i);
                }
                if let Some(id) = set(rule.id.as_deref()) {
                    result.by_id.entry(id.to_owned()).or_insert(i);
                }
                if set(rule.description.as_deref()).is_some() || set(rule.text.as_deref()).is_some()
                {
                    result.substring_rules.push(i);
                }
            }
        }
        result
    }

    pub fn is_empty(&self) -> bool {
        self.rules.is_empty()
    }

    pub fn rule(&self, index: usize) -> Option<&WidgetRule> {
        self.rules.get(index)?.as_ref()
    }

    /// Earliest matching rule wins, even when an earlier substring matches and a later ID
    /// or bounds match. Index iteration order is never used as rule priority.
    pub fn find(
        &self,
        bounds: Bounds,
        id: Option<&str>,
        description: Option<&str>,
        text: Option<&str>,
    ) -> Option<usize> {
        let exact = self
            .by_bounds
            .get(&bounds)
            .copied()
            .into_iter()
            .chain(id.and_then(|s| self.by_id.get(s).copied()))
            .min();
        for &index in &self.substring_rules {
            if exact.is_some_and(|i| index >= i) {
                break;
            }
            let rule = self.rules[index].as_ref().expect("compiled rule");
            let matches = |value: Option<&str>, pattern: Option<&str>| {
                value.zip(set(pattern)).is_some_and(|(v, p)| v.contains(p))
            };
            if matches(description, rule.description.as_deref())
                || matches(text, rule.text.as_deref())
            {
                return Some(index);
            }
        }
        exact
    }
}
