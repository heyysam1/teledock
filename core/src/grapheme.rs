//! Grapheme-cluster segmentation (chunking / size limits) and the
//! Live-mode text diff, whose backspace unit is [`edit_units`].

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

/// Split into Live-edit units: what one Backspace press in the target app
/// (Chrome / Windows edit controls) actually deletes. That is one code
/// point — a Bengali vowel sign or virama is its own unit, so টা -> টাই is
/// a plain insert of ই and আমি -> আম is one backspace — except that an
/// emoji sequence deletes as one: an emoji modifier, a variation
/// selector, a ZWJ and the code point after it, and a regional-indicator
/// pair all join the previous unit. The Kotlin `KeyboardDiff.editUnits`
/// implements the identical rule; the two must never drift.
pub fn edit_units(text: &str) -> Vec<&str> {
    fn is_regional_indicator(c: char) -> bool {
        ('\u{1F1E6}'..='\u{1F1FF}').contains(&c)
    }
    let mut out: Vec<&str> = Vec::new();
    for (start, c) in text.char_indices() {
        let cp = c as u32;
        let join_prev = match out.last() {
            None => false,
            Some(prev) => {
                (0x1F3FB..=0x1F3FF).contains(&cp) // emoji modifier (skin tone)
                    || (0xFE00..=0xFE0F).contains(&cp) // variation selector
                    || (0xE0100..=0xE01EF).contains(&cp) // variation selector supplement
                    || c == '\u{200D}' // ZWJ joins the previous unit
                    || prev.ends_with('\u{200D}') // ...and so does what follows it
                    || (is_regional_indicator(c)
                        && prev
                            .chars()
                            .rev()
                            .take_while(|&p| is_regional_indicator(p))
                            .count()
                            % 2
                            == 1)
            }
        };
        if join_prev {
            let prev = out.pop().unwrap();
            let prev_start = prev.as_ptr() as usize - text.as_ptr() as usize;
            out.push(&text[prev_start..start + c.len_utf8()]);
        } else {
            out.push(&text[start..start + c.len_utf8()]);
        }
    }
    out
}

/// One Live-mode edit step: delete `backspaces` edit units (see
/// [`edit_units`]) before the cursor, then insert `text`.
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

/// Diff `old` -> `new` as a single edit at the cursor, counted in edit
/// units so the backspaces match what the target app deletes per press.
pub fn diff(old: &str, new: &str) -> TextEdit {
    if old == new {
        return TextEdit {
            backspaces: 0,
            text: String::new(),
        };
    }
    let old_g = edit_units(old);
    let new_g = edit_units(new);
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

/// Apply an edit to a mirror string (desktop Live Input box, mock field,
/// tests): pop `backspaces` edit units from the end — the same units the
/// target app deletes per Backspace press — then append `text`.
pub fn apply_edit(mirror: &mut String, backspaces: u32, text: &str) {
    for _ in 0..backspaces {
        let clusters = edit_units(mirror);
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

    /// The target app (Chrome textbox / Windows edit): one Backspace
    /// deletes exactly one code point, never a whole grapheme cluster.
    /// This is the model the diff must satisfy; the old grapheme diff
    /// turned টা -> টাই into backspace + টাই, which landed as টটাই.
    fn apply_target_app(old: &str, edit: &TextEdit) -> String {
        let mut s = old.to_string();
        for _ in 0..edit.backspaces {
            s.pop();
        }
        s.push_str(&edit.text);
        s
    }

    fn type_steps_target_app(steps: &[&str]) -> String {
        let mut field = String::new();
        let mut prev = "";
        for step in steps {
            field = apply_target_app(&field, &diff(prev, step));
            assert_eq!(&field, step, "step {prev:?} -> {step:?}");
            prev = step;
        }
        field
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
        // Conjunct forming: ক -> ক্ষ is a plain insert of virama + ষ; the
        // target app would only delete ক itself if sent a backspace.
        let e = diff("ক", "ক্ষ");
        assert_eq!(e.backspaces, 0);
        assert_eq!(e.text, "্ষ");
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
        // One backspace deletes the ি code point only, leaving আম.
        assert_eq!(diff("আমি", "আম").backspaces, 1);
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
    fn apply_edit_pops_edit_units() {
        // One unit is one code point for Bengali: ক্ষ loses ষ only.
        let mut s = "আমি ক্ষ".to_string();
        apply_edit(&mut s, 1, "");
        assert_eq!(s, "আমি ক্");
        apply_edit(&mut s, 99, "x"); // more backspaces than text: stops at empty
        assert_eq!(s, "x");
        // ...but an emoji sequence is one unit and pops whole.
        let mut s = "hi 👍🏽".to_string();
        apply_edit(&mut s, 1, "");
        assert_eq!(s, "hi ");
        let mut s = "a🇧🇩".to_string();
        apply_edit(&mut s, 1, "");
        assert_eq!(s, "a");
    }

    #[test]
    fn edit_units_split_code_points_but_join_emoji() {
        assert_eq!(edit_units("টা"), vec!["ট", "া"]);
        assert_eq!(edit_units("ক্ষ"), vec!["ক", "্", "ষ"]);
        assert_eq!(edit_units("আমি"), vec!["আ", "ম", "ি"]);
        assert_eq!(edit_units("👍🏽"), vec!["👍🏽"]); // skin-tone modifier
        assert_eq!(edit_units("❤️"), vec!["❤️"]); // variation selector
        assert_eq!(edit_units("👨‍👩‍👧‍👦"), vec!["👨‍👩‍👧‍👦"]); // ZWJ sequence
        assert_eq!(edit_units("🇧🇩🇮🇳"), vec!["🇧🇩", "🇮🇳"]); // RI pairs
        assert_eq!(edit_units("a👍b"), vec!["a", "👍", "b"]);
    }

    #[test]
    fn typing_in_target_app_never_duplicates() {
        // Sami's real test: the old grapheme diff landed টটাইপ here.
        assert_eq!(type_steps_target_app(&["ট", "টা", "টাই", "টাইপ"]), "টাইপ");
        // টা -> টাই is insert-only now.
        let e = diff("টা", "টাই");
        assert_eq!(e.backspaces, 0);
        assert_eq!(e.text, "ই");
        assert_eq!(type_steps_target_app(&["ক", "ক্", "ক্ষ"]), "ক্ষ");
        assert_eq!(type_steps_target_app(&["লি", "লিখ", "লিখলে"]), "লিখলে");
        assert_eq!(type_steps_target_app(&["ক", "কর", "করে"]), "করে");
        // Voice revision: the tail word is replaced mid-stream.
        assert_eq!(
            type_steps_target_app(&["আমি বাজারে", "আমি বাজারে যাবো", "আমি বাজারে যাব", "আমি বাজারে যাব কাল"]),
            "আমি বাজারে যাব কাল"
        );
        // Deleting back through vowel signs, one code point per press.
        assert_eq!(type_steps_target_app(&["টাইপ", "টাই", "টা", "ট", ""]), "");
    }

    #[test]
    fn diff_emoji_modifier_is_one_backspace() {
        let e = diff("👍", "👍🏽");
        assert_eq!(e.backspaces, 1);
        assert_eq!(e.text, "👍🏽");
        assert_eq!(apply_target_app("👍", &e), "👍🏽");
        assert_eq!(apply("👍", &e), "👍🏽");
    }
}
