# Implementation Plan: Config Module for rudimentary.toml Parsing

## Overview
Add a config module to the Rudimentary crate that parses `rudimentary.toml` files. The module will handle both simple string dependencies and complex dependencies with ranges and positions.

## Requirements
- Module within existing crate (not a separate workspace crate)
- Use `toml` crate for parsing
- Parse only (no write functionality)
- Support both simple and complex source/target specifications

## Implementation Steps

### 1. Add TOML Dependency
**File**: `/Users/jwb/entwicklung/rudimentary/Cargo.toml`

Add to the `[dependencies]` section:
```toml
toml = "0.8"
```

### 2. Create Config Module
**File**: `/Users/jwb/entwicklung/rudimentary/src/config.rs` (NEW)

Create a single module file with the following components:

#### Data Structures
```rust
// Root configuration with dependencies map
pub struct RudimentaryConfig {
    pub dependencies: BTreeMap<String, Dependency>,
}

// Individual dependency - unified interface
pub struct Dependency {
    pub source: Source,
    pub target: Target,
}

// Source with path and range (tuple of two positions)
pub struct Source {
    pub path: String,
    pub range: (Position, Position),
}

// Target with path and single position
pub struct Target {
    pub path: String,
    pub position: Position,
}

// Position in a file - can be absolute line, pattern, or relative offset
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "snake_case")]
pub enum Position {
    /// Absolute line number (1-indexed, cannot be zero)
    AbsLineNo(NonZeroUsize),
    /// Pattern to match in the file
    Pattern(String),
    /// Relative line number offset (can be negative)
    RelLineNo(isize),
    /// Start of file (line 1)
    Start,
    /// End of file (last line)
    End,
}
```

All structs need `#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]`.

**Simple TOML mapping**: When TOML has simple strings:
```toml
source = "/path/to/file"
target = "/path/to/dest"
```
Deserialize to:
- `Source { path: "/path/to/file", range: (Position::Start, Position::End) }`
- `Target { path: "/path/to/dest", position: Position::Start }` (overwrite from start)

**Complex TOML mapping**: When TOML has objects:
```toml
source = { path = "/path", range = ["/pattern/", 100] }
target = { path = "/dest", position = "/MARKER/" }
```
Deserialize to:
- `Source { path: "/path", range: (Position::Pattern("/pattern/"), Position::RelLineNo(100)) }`
- `Target { path: "/dest", position: Position::Pattern("/MARKER/") }`

**Range array parsing**: The TOML array `range = ["/pattern/", 100]` needs special handling:
- First element (string): Parse as `Position::Pattern("/pattern/")`
- Second element (integer): Parse as `Position::RelLineNo(100)` (relative offset from first position)
- Result: Tuple `(Position::Pattern("/pattern/"), Position::RelLineNo(100))`

**Position parsing**: Target position can be:
- String: Parse as `Position::Pattern(string)`
- Integer (non-zero): Parse as `Position::AbsLineNo(NonZeroUsize::new(integer).unwrap())`
- Special strings: "start" → `Position::Start`, "end" → `Position::End`

**Note**: Need to import `std::num::NonZeroUsize` for the `AbsLineNo` variant.

#### Error Handling
```rust
#[derive(Error, Debug)]
pub enum ConfigError {
    #[error("Failed to read config file '{path}': {source}")]
    IoError { path: PathBuf, source: std::io::Error },

    #[error("Failed to parse TOML config: {message}")]
    ParseError { message: String, #[source] source: toml::de::Error },

    #[error("Config validation failed: {0}")]
    ValidationError(String),
}
```

#### Public API Functions
```rust
// Load from specific path
pub fn load_config<P: AsRef<Path>>(path: P) -> Result<RudimentaryConfig, ConfigError>

// Load from default ./rudimentary.toml
pub fn load_default_config() -> Result<RudimentaryConfig, ConfigError>

// Parse TOML string
pub fn parse_config(toml_str: &str) -> Result<RudimentaryConfig, ConfigError>
```

**No validation function needed** - types enforce correctness. If a `RudimentaryConfig` can be constructed, it's valid.

#### Custom Deserialization

Source and Target need custom `Deserialize` implementations to handle both simple strings and complex objects:

```rust
// For Source: handle both simple string and complex object
impl<'de> Deserialize<'de> for Source {
    fn deserialize<D>(deserializer: D) -> Result<Self, D::Error>
    where D: Deserializer<'de>
    {
        // Try deserializing as string first
        // If string:
        //   - Check if empty, return Err("path cannot be empty")
        //   - Return Source { path, range: (Start, End) }
        // If object: deserialize as SourceHelper with optional range field
        //   - Check if path is empty, return Err
        //   - If no range: use (Start, End), else parse range array
    }
}

// For Target: handle both simple string and complex object
impl<'de> Deserialize<'de> for Target {
    fn deserialize<D>(deserializer: D) -> Result<Self, D::Error>
    where D: Deserializer<'de>
    {
        // Try deserializing as string first
        // If string:
        //   - Check if empty, return Err("path cannot be empty")
        //   - Return Target { path, position: Start }
        // If object: deserialize as TargetHelper with optional position field
        //   - Check if path is empty, return Err
        //   - If no position: use Start, else parse position
    }
}
```

**Empty path checking**: Both deserializers reject empty paths immediately, returning a descriptive error. This ensures no `Source` or `Target` can exist with an empty path - it's a parse error, not a validation error.

#### Helper Methods

```rust
impl Dependency {
    /// Get the source path
    pub fn source_path(&self) -> &str {
        &self.source.path
    }

    /// Get the source range
    pub fn source_range(&self) -> &(Position, Position) {
        &self.source.range
    }

    /// Get the target path
    pub fn target_path(&self) -> &str {
        &self.target.path
    }

    /// Get the target position
    pub fn target_position(&self) -> &Position {
        &self.target.position
    }

    /// Check if this is a full file copy (Start to End range)
    pub fn is_full_file(&self) -> bool {
        matches!(self.source.range, (Position::Start, Position::End))
    }
}

impl Source {
    /// Create a simple source for full file
    pub fn simple(path: impl Into<String>) -> Self {
        Self {
            path: path.into(),
            range: (Position::Start, Position::End),
        }
    }
}

impl Target {
    /// Create a simple target that overwrites from start
    pub fn simple(path: impl Into<String>) -> Self {
        Self {
            path: path.into(),
            position: Position::Start,
        }
    }
}
```

#### Type Safety Notes

Domain model enforces correctness:
- `AbsLineNo(NonZeroUsize)` - cannot be zero by type system
- **Empty paths** - rejected during deserialization (parse error, not validation error). Custom Deserialize for Source/Target checks path.is_empty() and returns Err.
- `(RelLineNo, X)` ranges - type system allows but semantically questionable (documented but not prevented)

No validation function needed. If parsing succeeds, the object is valid. Invalid inputs fail during deserialization.

#### Usage Example - Matching on Position

```rust
// In main.rs or wherever dependencies are processed
for (name, dep) in config.dependencies {
    println!("Processing: {}", name);

    // Match on source range to determine copy strategy
    match dep.source.range {
        (Position::Start, Position::End) => {
            // Full file copy
            println!("  Copy entire file from {}", dep.source.path);
        }
        (Position::Pattern(ref pattern), Position::RelLineNo(count)) => {
            // Pattern-based range copy
            println!("  Copy {} lines starting from pattern '{}'", count, pattern);
        }
        (Position::AbsLineNo(start), Position::AbsLineNo(end)) => {
            // Line range copy
            println!("  Copy lines {} to {}", start, end);
        }
        _ => {
            println!("  Custom range strategy");
        }
    }

    // Match on target position to determine write strategy
    match dep.target.position {
        Position::Start => {
            // Overwrite file from beginning
            println!("  Write to {} (overwrite)", dep.target.path);
        }
        Position::Pattern(ref marker) => {
            // Inject at specific marker
            println!("  Inject at marker '{}' in {}", marker, dep.target.path);
        }
        Position::End => {
            // Append to file
            println!("  Append to {}", dep.target.path);
        }
        _ => {
            println!("  Custom write position");
        }
    }
}
```

### 3. Update Main Module
**File**: `/Users/jwb/entwicklung/rudimentary/src/main.rs`

Add at the top (after existing use statements):
```rust
mod config;
```

No other changes required initially. Future integration can iterate over `config.dependencies` and call `copy_file()` for each.

### 4. Comprehensive Testing
**File**: `/Users/jwb/entwicklung/rudimentary/src/config.rs` (tests section)

Add unit tests for:
- **Simple dependencies**: Strings deserialize to (Start, End) range and Start position
- **Complex source with range**: Array `[pattern, count]` deserializes to (Pattern, RelLineNo) tuple
- **Complex target with position**: String deserializes to Pattern position
- **Mixed configurations**: Combination of simple and complex deps
- **Position variants**: Test all Position types (AbsLineNo with NonZeroUsize, Pattern, RelLineNo, Start, End)
- **NonZeroUsize handling**: Integer line numbers correctly parse to NonZeroUsize
- **Parse errors**: Malformed TOML syntax, zero line numbers (parse fails, not validation fails)
- **Helper methods**: Test `.is_full_file()`, `.source_path()`, etc.
- **Real file test**: Load the actual `rudimentary.toml` file

Example test structure:
```rust
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_parse_simple_dependency() {
        let toml = r#"
            [dependencies.dep1]
            source = "/tmp/source.txt"
            target = "/tmp/dest.txt"
        "#;
        let config = parse_config(toml).unwrap();
        let dep = &config.dependencies["dep1"];

        assert_eq!(dep.source.path, "/tmp/source.txt");
        assert_eq!(dep.source.range, (Position::Start, Position::End));
        assert_eq!(dep.target.path, "/tmp/dest.txt");
        assert_eq!(dep.target.position, Position::Start);
        assert!(dep.is_full_file());
    }

    #[test]
    fn test_parse_complex_source_with_range() {
        let toml = r#"
            [dependencies.dep2]
            source = { path = "/tmp/source.txt", range = ["/abc/", 100] }
            target = "/tmp/dest.txt"
        "#;
        let config = parse_config(toml).unwrap();
        let dep = &config.dependencies["dep2"];

        assert_eq!(dep.source.path, "/tmp/source.txt");
        assert!(matches!(dep.source.range,
            (Position::Pattern(ref p), Position::RelLineNo(100)) if p == "/abc/"));
        assert!(!dep.is_full_file());
    }

    #[test]
    fn test_parse_complex_target_with_position() {
        let toml = r#"
            [dependencies.dep3]
            source = "/tmp/source.txt"
            target = { path = "/tmp/dest.txt", position = "/INJECT/" }
        "#;
        let config = parse_config(toml).unwrap();
        let dep = &config.dependencies["dep3"];

        assert_eq!(dep.target.path, "/tmp/dest.txt");
        assert!(matches!(dep.target.position,
            Position::Pattern(ref p) if p == "/INJECT/"));
    }

    #[test]
    fn test_parse_zero_line_number_fails() {
        // TOML with line number 0 should fail to parse (not validation error)
        let toml = r#"
            [dependencies.bad]
            source = { path = "/tmp/src.txt", range = [0, 10] }
            target = "/tmp/dest.txt"
        "#;
        // Should fail during parsing because NonZeroUsize::new(0) is None
        assert!(parse_config(toml).is_err());
    }

    #[test]
    fn test_parse_empty_path_fails() {
        // Empty source path should fail during deserialization
        let toml = r#"
            [dependencies.bad]
            source = ""
            target = "/tmp/dest.txt"
        "#;
        assert!(parse_config(toml).is_err());

        // Empty target path should also fail
        let toml = r#"
            [dependencies.bad]
            source = "/tmp/src.txt"
            target = ""
        "#;
        assert!(parse_config(toml).is_err());
    }

    #[test]
    fn test_helper_methods() {
        let dep = Dependency {
            source: Source::simple("/tmp/source.txt"),
            target: Target::simple("/tmp/dest.txt"),
        };

        assert_eq!(dep.source_path(), "/tmp/source.txt");
        assert_eq!(dep.target_path(), "/tmp/dest.txt");
        assert!(dep.is_full_file());
    }

    #[test]
    fn test_parse_actual_config_file() {
        let result = load_config("rudimentary.toml");
        assert!(result.is_ok());
        let config = result.unwrap();
        assert!(config.dependencies.contains_key("dep1"));
        assert!(config.dependencies.contains_key("dep2"));
    }
}
```

## Critical Files

1. **`/Users/jwb/entwicklung/rudimentary/Cargo.toml`** - Add `toml = "0.8"` dependency
2. **`/Users/jwb/entwicklung/rudimentary/src/config.rs`** - New module (250-400 lines estimated)
3. **`/Users/jwb/entwicklung/rudimentary/src/main.rs`** - Add `mod config;` declaration
4. **`/Users/jwb/entwicklung/rudimentary/rudimentary.toml`** - Use as test case

## Key Design Decisions

1. **Unified Dependency interface**: All dependencies use the same structure (`Dependency { source, target }`), with Source containing a range tuple and Target containing a single position. No separate variants - simpler to work with.

2. **Position enum for flexibility**: Single enum handles all position types (AbsLineNo, Pattern, RelLineNo, Start, End). Easy to match on and extend.

3. **Custom Deserialize for Source/Target**: Handle both simple strings (e.g., `source = "/path"`) and complex objects (e.g., `source = { path = "/path", range = [...] }`) transparently. Simple strings default to full file operations.

4. **Range as tuple of Positions**: `(Position, Position)` defines start and end. More flexible than separate Range enum - can combine any two position types (e.g., Pattern to RelLineNo).

5. **`BTreeMap` for dependencies**: Maintains deterministic ordering, consistent with existing codebase patterns.

6. **Helper methods on Dependency**: Convenient accessors like `.source_path()`, `.is_full_file()` make common operations simple without exposing internal structure.

7. **Type-driven correctness**: Use `NonZeroUsize` for `AbsLineNo` to make zero impossible. No validation layer needed - if a config parses successfully, it's valid. Make illegal states unrepresentable.

8. **Use existing infrastructure**: Leverage `serde`, `thiserror` already in dependencies. Consistent error handling patterns.

## Implementation Order

1. Add `toml` dependency to Cargo.toml
2. Create `config.rs` with data structures (use `NonZeroUsize` for `AbsLineNo`)
3. Add error types using `thiserror`
4. Implement custom deserialize for Source and Target
5. Implement parsing functions
6. Add helper methods
7. Add `mod config;` to main.rs
8. Write comprehensive tests
9. Verify with actual `rudimentary.toml`

## Edge Cases Handled

- Empty dependencies map - valid
- Missing optional fields in complex objects - defaults applied (Start/End range, Start position)
- Both simple and complex formats mixed - handled by custom deserialize
- Invalid TOML syntax - parse error
- **Empty paths** - parse error (rejected during deserialization)
- **Zero in AbsLineNo** - parse error (NonZeroUsize::new(0) is None)
- All invariants enforced during parsing - if object exists, it's valid

## Future Enhancements (Not in Scope)

- Schema versioning with `version` field
- Path expansion (`~`, environment variables)
- Glob patterns in source paths
- Config file writing/updating
- Path existence validation
