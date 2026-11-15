//! Encrypt Android signing credentials with a public-only GnuPG keyring.
//! rustc --edition=2024 -O tools/signing-key-backup.rs -o signing-key-backup
use std::{
    error::Error,
    fs::{self, File, OpenOptions},
    io::{self, Write},
    os::unix::fs::OpenOptionsExt,
    path::{Path, PathBuf},
    process::{Command, Stdio},
};
type Result<T> = std::result::Result<T, Box<dyn Error>>;

struct Temporary(PathBuf);
impl Drop for Temporary {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.0);
    }
}
fn private_file(path: &Path) -> io::Result<File> {
    OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(path)
}
fn archive_name(name: &str) -> bool {
    let Some(stamp) = name
        .strip_prefix("android-signing-")
        .and_then(|s| s.strip_suffix(".tar.gpg"))
    else {
        return false;
    };
    stamp.len() == 26
        && stamp.bytes().enumerate().all(|(i, b)| match i {
            8 => b == b'T',
            15 => b == b'.',
            25 => b == b'Z',
            _ => b.is_ascii_digit(),
        })
}
fn prune(destination: &Path, keep: usize) -> Result<usize> {
    if keep == 0 {
        return Err("Keep count must be at least one".into());
    }
    let mut archives = Vec::new();
    for entry in fs::read_dir(destination)? {
        let entry = entry?;
        // Never follow symlinks or remove recovery material or unrelated files.
        if entry.file_type()?.is_file() && entry.file_name().to_str().is_some_and(archive_name) {
            archives.push(entry.path());
        }
    }
    archives.sort();
    let remove = archives.len().saturating_sub(keep);
    for path in archives.into_iter().take(remove) {
        fs::remove_file(path)?;
    }
    Ok(remove)
}
fn backup(source: &Path, state: &Path, destination: &Path, keep: usize) -> Result<()> {
    if keep == 0 {
        return Err("Keep count must be at least one".into());
    }
    // Do not silently create a substitute destination if the sync folder is unavailable.
    if !source.is_dir() || !state.is_dir() || !destination.is_dir() {
        return Err(
            "Source, state, and Nextcloud destination directories must already exist".into(),
        );
    }
    let has_keystore =
        fs::read_dir(source)?.try_fold(false, |found, entry| -> io::Result<bool> {
            let entry = entry?;
            let key = matches!(
                entry.path().extension().and_then(|s| s.to_str()),
                Some("p12" | "jks" | "keystore")
            );
            Ok(found || (key && entry.file_type()?.is_file() && entry.metadata()?.len() > 0))
        })?;
    if !has_keystore {
        return Err("No nonempty signing keystore found; existing backups were retained".into());
    }
    let lock = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .mode(0o600)
        .open(state.join("backup.lock"))?;
    lock.try_lock()?;
    let recipient = fs::read_to_string(state.join("recipient.txt"))?;
    let recipient = recipient.trim();
    if !matches!(recipient.len(), 40 | 64) || !recipient.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err("recipient.txt must contain a full GnuPG fingerprint".into());
    }
    let keyring = state.join("public-keyring");
    let private_keys = keyring.join("private-keys-v1.d");
    if private_keys.exists() && fs::read_dir(private_keys)?.next().is_some() {
        return Err("Backup keyring must contain public keys only".into());
    }
    // No plaintext archive is ever written to disk or the sync directory.
    let archive = Command::new("tar")
        .args(["--create", "--gzip", "--file=-", "--directory"])
        .arg(source)
        .args(["--", "."])
        .output()?;
    if !archive.status.success() {
        return Err("Archiving failed; existing backups were retained".into());
    }
    let timestamp = Command::new("date")
        .args(["--utc", "+%Y%m%dT%H%M%S.%NZ"])
        .output()?;
    if !timestamp.status.success() {
        return Err("Could not read UTC timestamp".into());
    }
    let name = format!(
        "android-signing-{}.tar.gpg",
        String::from_utf8(timestamp.stdout)?.trim()
    );
    if !archive_name(&name) {
        return Err("Invalid timestamp".into());
    }
    let encrypted = Temporary(state.join(format!("encrypt-{}.partial", std::process::id())));
    let output = private_file(&encrypted.0)?;
    let mut process = Command::new("gpg")
        .args(["--no-options", "--homedir"])
        .arg(&keyring)
        .args([
            "--batch",
            "--no-tty",
            "--no-autostart",
            "--no-auto-key-retrieve",
            "--trust-model",
            "always",
            "--cipher-algo",
            "AES256",
            "--compress-algo",
            "none",
            "--recipient",
            recipient,
            "--encrypt",
        ])
        .stdin(Stdio::piped())
        .stdout(Stdio::from(output.try_clone()?))
        .stderr(Stdio::piped())
        .spawn()?;
    let input_result = process
        .stdin
        .take()
        .ok_or("No GnuPG input pipe")?
        .write_all(&archive.stdout);
    let result = process.wait_with_output()?;
    if !result.status.success() {
        return Err(format!(
            "Encryption failed; existing backups were retained: {}",
            String::from_utf8_lossy(&result.stderr)
        )
        .into());
    }
    input_result?;
    output.sync_all()?;
    if output.metadata()?.len() < 100 {
        return Err("Encrypted output is unexpectedly empty".into());
    }
    // Copy only finished ciphertext into Nextcloud, then publish it atomically.
    let staged = Temporary(destination.join(format!(".{name}.partial")));
    let mut delivery = private_file(&staged.0)?;
    io::copy(&mut File::open(&encrypted.0)?, &mut delivery)?;
    delivery.sync_all()?;
    let published = destination.join(name);
    if published.try_exists()? {
        return Err("Backup name collision; refusing to overwrite".into());
    }
    fs::rename(&staged.0, &published)?;
    // Retention runs only after a new encrypted archive has been safely published.
    let removed = prune(destination, keep)?;
    println!(
        "Encrypted backup: {} ({} bytes); retained at most {keep}, pruned {removed}",
        published.display(),
        output.metadata()?.len()
    );
    Ok(())
}
fn main() {
    let args: Vec<_> = std::env::args_os().skip(1).collect();
    let result = (|| -> Result<()> {
        if !(3..=4).contains(&args.len()) {
            return Err(
                "Usage: signing-key-backup SOURCE_DIR STATE_DIR NEXTCLOUD_DIR [KEEP=12]".into(),
            );
        }
        let keep = args
            .get(3)
            .map(|s| {
                s.to_str()
                    .ok_or("Invalid keep count")?
                    .parse::<usize>()
                    .map_err(|_| "Invalid keep count")
            })
            .transpose()?
            .unwrap_or(12);
        backup(
            Path::new(&args[0]),
            Path::new(&args[1]),
            Path::new(&args[2]),
            keep,
        )
    })();
    if let Err(error) = result {
        eprintln!("Signing-key backup failed: {error}");
        std::process::exit(1);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn fixture() -> PathBuf {
        let path = std::env::temp_dir().join(format!(
            "signing-backup-test-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        fs::create_dir(&path).unwrap();
        path
    }
    #[test]
    fn retention_preserves_newest_and_never_removes_recovery_or_links() {
        let dir = fixture();
        for day in 1..=15 {
            fs::write(
                dir.join(format!(
                    "android-signing-202611{day:02}T180000.000000000Z.tar.gpg"
                )),
                b"ciphertext",
            )
            .unwrap();
        }
        fs::write(dir.join("recovery-key.asc"), b"protected recovery key").unwrap();
        fs::write(dir.join("android-signing-important.tar.gpg"), b"unrelated").unwrap();
        std::os::unix::fs::symlink(
            "recovery-key.asc",
            dir.join("android-signing-20261001T180000.000000000Z.tar.gpg"),
        )
        .unwrap();
        assert_eq!(prune(&dir, 12).unwrap(), 3);
        assert!(
            !dir.join("android-signing-20261103T180000.000000000Z.tar.gpg")
                .exists()
        );
        assert!(
            dir.join("android-signing-20261104T180000.000000000Z.tar.gpg")
                .exists()
        );
        assert!(dir.join("recovery-key.asc").exists());
        assert!(dir.join("android-signing-important.tar.gpg").exists());
        assert!(
            dir.join("android-signing-20261001T180000.000000000Z.tar.gpg")
                .symlink_metadata()
                .unwrap()
                .file_type()
                .is_symlink()
        );
        assert!(prune(&dir, 0).is_err());
        fs::remove_dir_all(dir).unwrap();
    }
    #[test]
    fn failed_encryption_retains_existing_archives_and_leaves_no_partial_files() {
        let dir = fixture();
        let source = dir.join("source");
        let state = dir.join("state");
        let destination = dir.join("destination");
        for path in [&source, &state, &destination, &state.join("public-keyring")] {
            fs::create_dir(path).unwrap();
        }
        fs::write(source.join("signing.p12"), b"test keystore").unwrap();
        fs::write(
            state.join("recipient.txt"),
            "0123456789012345678901234567890123456789",
        )
        .unwrap();
        let old = destination.join("android-signing-20260101T000000.000000000Z.tar.gpg");
        fs::write(&old, b"existing backup").unwrap();
        assert!(backup(&source, &state, &destination, 1).is_err());
        assert_eq!(fs::read(&old).unwrap(), b"existing backup");
        assert_eq!(fs::read_dir(&destination).unwrap().count(), 1);
        assert!(
            !state
                .join(format!("encrypt-{}.partial", std::process::id()))
                .exists()
        );
        fs::remove_dir_all(dir).unwrap();
    }
}
