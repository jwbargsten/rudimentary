use crate::config::Position::{AbsLineNo, Pattern};
use serde::__private228::de::Content::I32;
use serde::de::{Error, Visitor};
use serde::{Deserialize, Deserializer, Serialize, de};
use std::collections::BTreeMap;
use std::io::Empty;
use std::num::IntErrorKind::PosOverflow;
use std::num::NonZeroUsize;
use std::path::{Path, PathBuf};
use std::str::FromStr;
use std::{fmt, fs};
use thiserror::Error;

#[derive(Error, Debug)]
pub enum ConfigError {
    #[error("Failed to read config file '{path}': {source}")]
    IoError {
        path: PathBuf,
        #[source]
        source: std::io::Error,
    },

    #[error("Failed to parse TOML config: {message}")]
    ParseError {
        message: String,
        #[source]
        source: toml::de::Error,
    },
}

#[derive(Debug, Clone, Deserialize, PartialEq)]
pub struct Config {
    pub dependencies: BTreeMap<String, Dependency>,
}

#[derive(Debug, Clone, Deserialize, PartialEq)]
pub struct Dependency {
    pub source: Source,
    pub target: Target,
    #[serde(default)]
    pub update_hook: Vec<String>,
}

#[derive(Debug, Clone, Deserialize, PartialEq)]
pub struct Source {
    pub path: String,
    #[serde(default = "default_range")]
    pub range: (Position, Position),
}

fn default_range() -> (Position, Position) {
    (Position::Start, Position::End)
}
fn default_pos() -> Position {
    Position::Start
}

#[derive(Debug, Clone, Deserialize, PartialEq)]
pub struct Target {
    pub path: String,
    #[serde(default = "default_pos")]
    pub position: Position,
}

#[derive(Debug, Clone, PartialEq)]
pub enum Position {
    AbsLineNo(NonZeroUsize),
    Pattern(String),
    RelLineNo(isize),
    Start,
    End,
}

impl<'de> Deserialize<'de> for Position {
    fn deserialize<D>(de: D) -> Result<Self, D::Error>
    where
        D: Deserializer<'de>,
    {
        de.deserialize_str(PositionVisitor)
    }
}

struct PositionVisitor;

impl<'de> Visitor<'de> for PositionVisitor {
    type Value = Position;

    fn expecting(&self, formatter: &mut fmt::Formatter) -> fmt::Result {
        formatter.write_str("a line number")
    }
    fn visit_i64<E>(self, v: i64) -> Result<Self::Value, E>
    where
        E: Error,
    {
        v.try_into()
            .ok()
            .and_then(NonZeroUsize::new)
            .map(|r| AbsLineNo(r))
            .ok_or_else(|| de::Error::custom(format!("invalid line number: {}", v)))
    }

    fn visit_str<E>(self, value: &str) -> Result<Self::Value, E>
    where
        E: Error,
    {
        match value {
            "start" => Ok(Position::Start),
            "end" => Ok(Position::End),
            v if v.starts_with("/") && v.ends_with("/") => {
                let pattern = &v[1..v.len() - 1];
                Ok(Pattern(pattern.to_string()))
            }
            v if v.starts_with("+") => {
                let lines = &v[1..v.len()];
                usize::from_str(lines)
                    .ok()
                    .and_then(NonZeroUsize::new)
                    .map(|z| AbsLineNo(z))
                    .ok_or_else(|| de::Error::custom(format!("invalid relative line number: {}", v)))
            }
            v => usize::from_str(v)
                .ok()
                .and_then(NonZeroUsize::new)
                .map(|r| AbsLineNo(r))
                .ok_or_else(|| de::Error::custom(format!("invalid line number: {}", v))),
        }
    }
}

pub fn load_config<P: AsRef<Path>>(path: P) -> Result<Config, ConfigError> {
    let path_ref = path.as_ref();

    let contents = fs::read_to_string(path_ref).map_err(|e| ConfigError::IoError {
        path: path_ref.to_path_buf(),
        source: e,
    })?;

    parse_config(&contents)
}

pub fn parse_config(contents: &str) -> Result<Config, ConfigError> {
    toml::from_str(contents).map_err(|e| ConfigError::ParseError {
        message: e.to_string(),
        source: e,
    })
}

impl Dependency {}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_parse_simple_dependency() {
        let toml = r#"
            [dependencies.dep1]
            source = { path = "/tmp/source.txt" }
            target = { path = "/tmp/dest.txt" }
        "#;
        let config = parse_config(toml).unwrap();
        let dep = &config.dependencies["dep1"];

        assert_eq!(dep.source.path, "/tmp/source.txt");
        assert_eq!(dep.source.range, (Position::Start, Position::End));
        assert_eq!(dep.target.path, "/tmp/dest.txt");
        assert_eq!(dep.target.position, Position::Start);
    }

    #[test]
    fn test_parse_complex_source_with_range() {
        let toml = r#"
            [dependencies.dep2]
            source = { path = "/tmp/source.txt", range = ["/abc/", 100] }
            target = { path = "/tmp/dest.txt" }
        "#;
        let config = parse_config(toml).unwrap();
        let dep = &config.dependencies["dep2"];

        assert_eq!(dep.source.path, "/tmp/source.txt");
        assert_eq!(
            dep.source.range,
            (
                Position::Pattern("abc".to_string()),
                Position::AbsLineNo(NonZeroUsize::new(100).unwrap())
            )
        );
    }

    #[test]
    fn test_parse_zero_line_number_fails() {
        let toml = r#"
            [dependencies.bad]
            source = { path = "/tmp/src.txt", range = [0, 10] }
            target = { path = "/tmp/dest.txt" }
        "#;
        assert!(parse_config(toml).is_err());
    }

    #[test]
    fn test_parse_empty_path_fails() {
        // Empty source path should fail during deserialization
        let toml = r#"
            [dependencies.bad]
            source = { path = "" }
            target = { path = "/tmp/dest.txt" }
        "#;
        assert!(parse_config(toml).is_err());

        let toml = r#"
            [dependencies.bad]
            source = { path = "/tmp/src.txt" }
            target = { path = "" }
        "#;
        assert!(parse_config(toml).is_err());
    }

    #[test]
    fn test_position_variants() {
        // Test absolute line number
        let toml = r#"
            [dependencies.test]
            source = { path = "/tmp/src.txt", range = [10, 20] }
            target = { path = "/tmp/dest.txt" }
        "#;
        let config = parse_config(toml).unwrap();
        let dep = &config.dependencies["test"];

        assert!(matches!(dep.source.range.0, Position::AbsLineNo(_)));
        assert!(matches!(dep.source.range.1, Position::AbsLineNo(_)));

        let toml = r#"
            [dependencies.test2]
            source = { path = "/tmp/src.txt", range = ["start", "end"] }
            target = { path = "/tmp/dest.txt", position = "start" }
        "#;
        let config = parse_config(toml).unwrap();
        let dep = &config.dependencies["test2"];

        assert_eq!(dep.source.range, (Position::Start, Position::End));
        assert_eq!(dep.target.position, Position::Start);
    }
}
