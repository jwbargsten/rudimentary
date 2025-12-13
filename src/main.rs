use std::path::PathBuf;

fn main() {
    println!("Hello, world!");
}

fn handleDirectory() -> () {
    todo!();
}

fn handleFile() -> () {
    // mkdir
    todo!();
}

fn cp(files: &[PathBuf]) {
    // copy files

}

fn handleGitRepoSpec() -> () {
    todo!();
    // shallow partitial clone into tmp dir
    // copy file, check checksum (exclude line endings and newlines and spaces) (make it an opt, default no space) with old version (from lock file)
    // overwrite prompt, store as .new.extension for new
}

fn handleUrl() -> () {
    todo!();
}
