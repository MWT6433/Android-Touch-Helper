//! Bounded, versioned binary protocol. No platform objects, handles, pointers or JNI here.
use touchhelper_core::matcher::{Bounds, KeywordProfile, Keywords, WidgetRule, Widgets};

pub const ABI: i32 = 2;
pub const MAX_BYTES: usize = 1024 * 1024;
const MAGIC: u32 = 0x33524854; // THR3 in little endian.
const MAX_RULES: usize = 4096;
const MAX_NODES: usize = 256;
const MAX_STRING: usize = 16 * 1024;
const MAX_CHILDREN: usize = 5;
const RULES: i32 = 1;
const BATCH: i32 = 2;
const REPLY: i32 = 3;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WireError {
    Invalid,
    Limit,
    Utf8,
    Version,
}

type Result<T> = std::result::Result<T, WireError>;

struct Reader<'a> {
    bytes: &'a [u8],
    pos: usize,
}

impl<'a> Reader<'a> {
    fn new(bytes: &'a [u8], kind: i32) -> Result<Self> {
        if bytes.len() > MAX_BYTES {
            return Err(WireError::Limit);
        }
        let mut r = Self { bytes, pos: 0 };
        if r.int()? as u32 != MAGIC || r.int()? != ABI || r.int()? != kind {
            return Err(WireError::Version);
        }
        Ok(r)
    }

    fn take(&mut self, len: usize) -> Result<&'a [u8]> {
        let end = self.pos.checked_add(len).ok_or(WireError::Limit)?;
        let v = self.bytes.get(self.pos..end).ok_or(WireError::Invalid)?;
        self.pos = end;
        Ok(v)
    }

    fn int(&mut self) -> Result<i32> {
        Ok(i32::from_le_bytes(
            self.take(4)?.try_into().map_err(|_| WireError::Invalid)?,
        ))
    }

    fn count(&mut self, max: usize) -> Result<usize> {
        let n = usize::try_from(self.int()?).map_err(|_| WireError::Invalid)?;
        if n > max {
            return Err(WireError::Limit);
        }
        Ok(n)
    }

    fn flag(&mut self) -> Result<bool> {
        match self.int()? {
            0 => Ok(false),
            1 => Ok(true),
            _ => Err(WireError::Invalid),
        }
    }

    fn string(&mut self) -> Result<Option<&'a str>> {
        let len = self.int()?;
        if len == -1 {
            return Ok(None);
        }
        let n = usize::try_from(len).map_err(|_| WireError::Invalid)?;
        if n > MAX_STRING {
            return Err(WireError::Limit);
        }
        std::str::from_utf8(self.take(n)?)
            .map(Some)
            .map_err(|_| WireError::Utf8)
    }

    fn bounds(&mut self) -> Result<Bounds> {
        Ok(Bounds {
            left: self.int()?,
            top: self.int()?,
            right: self.int()?,
            bottom: self.int()?,
        })
    }

    fn finish(self) -> Result<()> {
        if self.pos == self.bytes.len() {
            Ok(())
        } else {
            Err(WireError::Invalid)
        }
    }
}

pub struct CompiledRules {
    keywords: Keywords,
    widgets: Widgets,
    excluded: Option<String>,
}

pub fn compile(bytes: &[u8]) -> Result<CompiledRules> {
    let mut r = Reader::new(bytes, RULES)?;
    let profile = if r.flag()? {
        let sep_count = r.count(256)?;
        let mut separators = Vec::with_capacity(sep_count);
        for _ in 0..sep_count {
            separators.push(u32::try_from(r.int()?).map_err(|_| WireError::Invalid)?);
        }
        let fold_count = r.count(8192)?;
        let mut fold = Vec::with_capacity(fold_count);
        for _ in 0..fold_count {
            let from = u32::try_from(r.int()?).map_err(|_| WireError::Invalid)?;
            let to = u32::try_from(r.int()?).map_err(|_| WireError::Invalid)?;
            fold.push((from, to));
        }
        KeywordProfile::runtime(fold, separators).ok_or(WireError::Invalid)?
    } else {
        KeywordProfile::default()
    };
    let excluded = r.string()?.map(str::to_owned);
    let count = r.count(MAX_RULES)?;
    let mut keywords = Vec::with_capacity(count);
    for _ in 0..count {
        keywords.push(r.string()?);
    }
    let count = r.count(MAX_RULES)?;
    let mut widgets = Vec::with_capacity(count);
    for _ in 0..count {
        if !r.flag()? {
            widgets.push(None);
            continue;
        }
        let bounds = if r.flag()? { Some(r.bounds()?) } else { None };
        let id = r.string()?.map(str::to_owned);
        let description = r.string()?.map(str::to_owned);
        let text = r.string()?.map(str::to_owned);
        let gesture_only = r.flag()?;
        widgets.push(Some(WidgetRule {
            bounds,
            id,
            description,
            text,
            gesture_only,
        }));
    }
    r.finish()?;
    Ok(CompiledRules {
        keywords: Keywords::compile_profile(&keywords, profile),
        widgets: Widgets::compile(widgets),
        excluded,
    })
}

fn put_int(out: &mut Vec<u8>, value: i32) {
    out.extend(value.to_le_bytes());
}
fn index(value: Option<usize>) -> i32 {
    value.map_or(-1, |i| i32::try_from(i).expect("bounded rule count"))
}

pub fn evaluate(rules: &CompiledRules, bytes: &[u8]) -> Result<Vec<u8>> {
    let mut r = Reader::new(bytes, BATCH)?;
    let count = r.count(MAX_NODES)?;
    let mut out = Vec::with_capacity(16 + count * 12);
    for n in [MAGIC as i32, ABI, REPLY, count as i32] {
        put_int(&mut out, n);
    }
    for _ in 0..count {
        let bounds = r.bounds()?;
        let id = r.string()?;
        let description = r.string()?;
        let text = r.string()?;
        let children_count = r.count(MAX_CHILDREN)?;
        let mut children = [None; MAX_CHILDREN];
        for child in &mut children[..children_count] {
            *child = r.string()?;
        }
        let excluded = rules.excluded.as_deref();
        put_int(
            &mut out,
            index(rules.widgets.find(bounds, id, description, text)),
        );
        put_int(
            &mut out,
            index(rules.keywords.find(text, description, excluded)),
        );
        put_int(
            &mut out,
            index(
                rules
                    .keywords
                    .find_composite(&children[..children_count], excluded),
            ),
        );
    }
    r.finish()?;
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn ints(values: &[i32]) -> Vec<u8> {
        let mut out = vec![];
        for &v in values {
            put_int(&mut out, v);
        }
        out
    }
    fn string(out: &mut Vec<u8>, value: Option<&str>) {
        match value {
            None => put_int(out, -1),
            Some(v) => {
                put_int(out, v.len() as i32);
                out.extend(v.as_bytes());
            }
        }
    }
    fn empty_rules() -> Vec<u8> {
        ints(&[MAGIC as i32, ABI, RULES, 0, -1, 0, 0])
    }
    #[test]
    fn null_empty_and_multibyte_roundtrip() {
        let mut rules = ints(&[MAGIC as i32, ABI, RULES, 0, -1, 3]);
        string(&mut rules, None);
        string(&mut rules, Some(""));
        string(&mut rules, Some("跳过"));
        rules.extend(ints(&[1, 1, 0]));
        string(&mut rules, Some("id"));
        string(&mut rules, None);
        string(&mut rules, None);
        put_int(&mut rules, 0);
        let compiled = compile(&rules).unwrap();
        let mut batch = ints(&[MAGIC as i32, ABI, BATCH, 1, 0, 0, 10, 10]);
        string(&mut batch, Some("id"));
        string(&mut batch, None);
        string(&mut batch, Some("跳·过"));
        put_int(&mut batch, 2);
        string(&mut batch, Some("跳"));
        string(&mut batch, Some("过"));
        assert_eq!(
            evaluate(&compiled, &batch).unwrap(),
            ints(&[MAGIC as i32, ABI, REPLY, 1, 0, 2, 2])
        );
    }
    #[test]
    fn rejects_limits_versions_trailing_and_invalid_utf8() {
        assert!(matches!(
            compile(&ints(&[MAGIC as i32, 99, RULES])),
            Err(WireError::Version)
        ));
        assert!(matches!(
            compile(&ints(&[MAGIC as i32, ABI, RULES, 0, -1, 4097])),
            Err(WireError::Limit)
        ));
        let mut invalid = ints(&[MAGIC as i32, ABI, RULES, 0, 1]);
        invalid.push(255);
        assert!(matches!(compile(&invalid), Err(WireError::Utf8)));
        let mut trailing = empty_rules();
        trailing.push(0);
        assert!(matches!(compile(&trailing), Err(WireError::Invalid)));
        assert!(matches!(
            compile(&vec![0; MAX_BYTES + 1]),
            Err(WireError::Limit)
        ));
        let rules = compile(&empty_rules()).unwrap();
        assert_eq!(
            evaluate(&rules, &ints(&[MAGIC as i32, ABI, BATCH, 257])),
            Err(WireError::Limit)
        );
    }
    #[test]
    fn arbitrary_truncation_and_mutation_never_panics() {
        let good = empty_rules();
        let rules = compile(&good).unwrap();
        for end in 0..good.len() {
            assert!(compile(&good[..end]).is_err());
        }
        let mut seed = 0x123456789abcdef0u64;
        for i in 0..20_000 {
            seed ^= seed << 13;
            seed ^= seed >> 7;
            seed ^= seed << 17;
            let mut data = if i % 2 == 0 {
                good.clone()
            } else {
                ints(&[MAGIC as i32, ABI, BATCH, 0])
            };
            let at = seed as usize % data.len();
            data[at] = (seed >> 8) as u8;
            let _ = compile(&data);
            let _ = evaluate(&rules, &data);
        }
    }
}
