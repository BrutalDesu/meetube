/// Zero-regex line parser for AutoEq `INDEX.md` markdown (~9,000 entries):
/// matches `- [<name>](./<path>) by <source>`.
pub struct AutoEqEntry {
    pub name: String,
    pub path: String,
    pub source: String,
    pub search_lower: String,
}

pub fn parse_index_markdown(text: &str) -> Vec<AutoEqEntry> {
    let mut out = Vec::with_capacity(8192);
    for raw_line in text.lines() {
        let line = raw_line.trim_end_matches('\r');
        let Some(rest) = line.strip_prefix("- [") else {
            continue;
        };
        let Some(close_bracket) = rest.find("](./") else {
            continue;
        };
        let name = &rest[..close_bracket];
        let after_path_prefix = &rest[close_bracket + 4..];
        let Some(by_idx) = after_path_prefix.find(") by ") else {
            continue;
        };
        let path = &after_path_prefix[..by_idx];
        let source = &after_path_prefix[by_idx + 5..];
        if name.is_empty() || path.is_empty() || source.is_empty() {
            continue;
        }
        let mut search_lower = String::with_capacity(name.len() + 1 + source.len());
        search_lower.push_str(name);
        search_lower.push(' ');
        search_lower.push_str(source);
        search_lower.make_ascii_lowercase();
        out.push(AutoEqEntry {
            name: name.to_string(),
            path: path.to_string(),
            source: source.to_string(),
            search_lower,
        });
    }
    out
}

/// Filters parsed entries matching every whitespace-separated word (already lowercased),
/// returning matching row indices.
pub fn filter_indices(search_corpus: &[String], query_lower: &str) -> Vec<i32> {
    let words: Vec<&str> = query_lower.split_whitespace().collect();
    if words.is_empty() {
        return (0..search_corpus.len() as i32).collect();
    }
    let mut indices = Vec::with_capacity(256);
    for (i, row) in search_corpus.iter().enumerate() {
        if words.iter().all(|w| row.contains(w)) {
            indices.push(i as i32);
        }
    }
    indices
}
