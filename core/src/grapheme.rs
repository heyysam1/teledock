//! Grapheme-cluster segmentation and the Live-mode text diff.

use unicode_segmentation::UnicodeSegmentation;

/// Split into extended grapheme clusters, with two joining rules on top of
/// UAX #29 that matter for Bengali typing and that Android's BreakIterator
/// does not apply by itself
pub fn graphemes(text: &str) -> Vec<&str> {
    let mut out: Vec<&str> = Vec::new();
    for cluster in text.graphemes(true) {
        let join_prev = match out.last() {
            None => false,
            Some(prev) => {
                prev.ends_with('\u{09CD}') // Bengali virama: conjunct forming
                    || prev.ends_with('\u{200D}') // ZWJ joins forward
                    || cluster == "\u{200C}" // lone ZWNJ belongs to the left
                    || cluster.starts_with('\u{200C}')
            }
        };
        if join_prev {
            let prev = out.pop().unwrap();
            // Prev and cluster are adjacent slices of `text`.
            let start = prev.as_ptr() as usize - text.as_ptr() as usize;
            let end = start + prev.len() + cluster.len();
            out.push(&text[start..end]);
        } else {
            out.push(cluster);
        }
    }
    out
}

pub fn grapheme_count(text: &str) -> usize {
    graphemes(text).len()
}

/// One Live-mode edit step: delete `backspaces` grapheme clusters before the
/// cursor, then insert `text`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TextEdit {
    pub backspaces: u32,
    pub text: String,
}

impl TextEdit {
    pub fn is_noop(&self) -> bool {
        self.backspaces == 0 && self.text.is_empty()
    }
}

/// Diff `old` -> `new` as a single edit at the cursor.
pub fn diff(old: &str, new: &str) -> TextEdit {
    if old == new {
        return TextEdit {
            backspaces: 0,
            text: String::new(),
        };
    }
    let old_g = graphemes(old);
    let new_g = graphemes(new);
    let mut prefix = 0;
    while prefix < old_g.len() && prefix < new_g.len() && old_g[prefix] == new_g[prefix] {
        prefix += 1;
    }
    // Cursor is at the end of `old`; everything from the first difference
    // onward must be removed and the new tail inserted.
    let backspaces = (old_g.len() - prefix) as u32;
    let text: String = new_g[prefix..].concat();
    TextEdit { backspaces, text }
}

/// Apply an edit to a mirror string (desktop Live Input box + tests): pop
/// `backspaces` grapheme clusters from the end, then append `text`.
pub fn apply_edit(mirror: &mut String, backspaces: u32, text: &str) {
    for _ in 0..backspaces {
        let clusters = graphemes(mirror);
        match clusters.last() {
            Some(last) => {
                let new_len = mirror.len() - last.len();
                mirror.truncate(new_len);
            }
            None => break,
        }
    }
    mirror.push_str(text);
}

/// Split long text into chunks of at most `max_graphemes` clusters, never
/// splitting a cluster (or a surrogate pair).
pub fn chunk_text(text: &str, max_graphemes: usize) -> Vec<String> {
    if text.is_empty() {
        return Vec::new();
    }
    let max = max_graphemes.max(1);
    let clusters = graphemes(text);
    clusters.chunks(max).map(|c| c.concat()).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn apply(old: &str, edit: &TextEdit) -> String {
        let mut s = old.to_string();
        apply_edit(&mut s, edit.backspaces, &edit.text);
        s
    }

    #[test]
    fn bengali_conjuncts_and_vowel_signs_are_one_cluster() {
        assert_eq!(graphemes("ক্ষ"), vec!["ক্ষ"]);
        assert_eq!(graphemes("স্ত্রী"), vec!["স্ত্রী"]);
        assert_eq!(graphemes("আমি"), vec!["আ", "মি"]);
        assert_eq!(graphemes("বাংলা"), vec!["বাং", "লা"]);
        assert_eq!(graphemes("কেমন আছো"), vec!["কে", "ম", "ন", " ", "আ", "ছো"]);
    }

    #[test]
    fn zwj_zwnj_sequences_stay_together() {
        // র + ZWJ + য (র‌্য as typed with ZWJ)
        assert_eq!(grapheme_count("র\u{200D}য"), 1);
        // ক + ZWNJ + ষ: ZWNJ blocks the conjunct, so it stays with the left
        // cluster and ষ is its own unit (same as BreakIterator).
        assert_eq!(graphemes("ক\u{200C}ষ"), vec!["ক\u{200C}", "ষ"]);
        // Family emoji ZWJ sequence is one cluster.
        assert_eq!(grapheme_count("👨‍👩‍👧‍👦"), 1);
        assert_eq!(grapheme_count("🇧🇩"), 1); // flag
        assert_eq!(grapheme_count("👍🏽"), 1); // skin tone
    }

    #[test]
    fn diff_append_typing() {
        let e = diff("আমি", "আমি ভালো");
        assert_eq!(e.backspaces, 0);
        assert_eq!(e.text, " ভালো");
        assert_eq!(apply("আমি", &e), "আমি ভালো");
    }

    #[test]
    fn diff_avro_composition_steps() {
        // Avro builds আমি in stages; each stage replaces the tail.
        let steps = ["আ", "আম", "আমি"];
        let mut pc = String::new();
        let mut prev = "";
        for step in steps {
            let e = diff(prev, step);
            pc = apply(&pc, &e);
            assert_eq!(pc, step);
            prev = step;
        }
        // Conjunct forming: ক -> ক্ষ
        let e = diff("ক", "ক্ষ");
        assert_eq!(e.backspaces, 1);
        assert_eq!(apply("ক", &e), "ক্ষ");
        // Half-typed conjunct with trailing virama.
        let e = diff("ক্", "ক্ষ");
        assert_eq!(apply("ক্", &e), "ক্ষ");
    }

    #[test]
    fn diff_autocorrect_and_voice_replacement() {
        let e = diff("ami valo achi", "আমি ভালো আছি");
        assert_eq!(apply("ami valo achi", &e), "আমি ভালো আছি");
        // Autocorrect changes an earlier word; tail is re-inserted.
        let old = "আমি বাজারে যাবো";
        let new = "আমি বাজারে যাব";
        let e = diff(old, new);
        assert_eq!(apply(old, &e), new);
        let old = "the quick brown fox";
        let new = "the quick red fox jumps";
        let e = diff(old, new);
        assert_eq!(apply(old, &e), new);
    }

    #[test]
    fn diff_cursor_middle_edit_reinserts_tail() {
        let old = "আমি স্কুলে যাই";
        let new = "আমি কলেজে যাই";
        let e = diff(old, new);
        assert!(e.backspaces > 0);
        assert_eq!(apply(old, &e), new);
        // Insert in the middle only.
        let e = diff("abcd", "abXcd");
        assert_eq!(e.backspaces, 2); // cd removed, Xcd inserted
        assert_eq!(e.text, "Xcd");
        assert_eq!(apply("abcd", &e), "abXcd");
    }

    #[test]
    fn diff_deletion_and_clear() {
        assert_eq!(diff("আমি", "আম").backspaces, 1); // মি is one cluster
        let e = diff("hello", "");
        assert_eq!(e.backspaces, 5);
        assert_eq!(apply("hello", &e), "");
        assert!(diff("same", "same").is_noop());
        assert!(diff("", "").is_noop());
    }

    #[test]
    fn diff_emoji_replacement() {
        let e = diff("hi 👍", "hi 👍🏽");
        assert_eq!(e.backspaces, 1);
        assert_eq!(apply("hi 👍", &e), "hi 👍🏽");
        let e = diff("a👨‍👩‍👧‍👦b", "ab");
        assert_eq!(apply("a👨‍👩‍👧‍👦b", &e), "ab");
    }

    #[test]
    fn chunking_never_splits_clusters() {
        let text = "ক্ষ".repeat(10);
        let chunks = chunk_text(&text, 3);
        assert_eq!(chunks.len(), 4);
        assert_eq!(chunks.concat(), text);
        for c in &chunks {
            assert!(grapheme_count(c) <= 3);
        }
        assert!(chunk_text("", 2000).is_empty());
        let long = "আ".repeat(4500);
        let chunks = chunk_text(&long, 2000);
        assert_eq!(chunks.len(), 3);
        assert_eq!(grapheme_count(&chunks[2]), 500);
    }

    #[test]
    fn apply_edit_pops_whole_clusters() {
        let mut s = "আমি ক্ষ".to_string();
        apply_edit(&mut s, 1, "");
        assert_eq!(s, "আমি ");
        apply_edit(&mut s, 99, "x"); // more backspaces than text: stops at empty
        assert_eq!(s, "x");
    }
}
