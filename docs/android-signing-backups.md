# Encrypted Android signing-key backups

This machine backs up `~/.android/keystores/` into
`/mnt/d/Users/jamus/Nextcloud/Backups/AndroidSigningKeys/` every Sunday at
18:00 local time, with up to five minutes of scheduling jitter. The newest 12
successful archives are retained. A missed run catches up when the user scheduler
next starts, including the next login; the machine is not woken from sleep.
Nextcloud's desktop client uploads the encrypted files through its existing sync.

## Password and key custody

The job uses a dedicated **public** GnuPG encryption key, separate from the Android
app-signing key. It never needs the recovery password or a private decryption key.
The private key is password-protected and exported to
`recovery/protected-recovery-key.asc` in the backup folder. The public key is
`recovery/public-key.asc`. These recovery files are excluded from archive retention.

The generated recovery password is stored only on this machine at:

```
~/.local/share/android-signing-backup/recovery-password.txt
```

**Save that password in an independently recoverable password manager or offline
copy now.** The local password file alone does not protect against loss of the
machine. Do not put a plaintext copy of this password in Nextcloud. This password
unlocks the backup recovery key; the Android keystore's separate password is
included inside each encrypted backup.

The local recovery password, protected-key copy, and public keyring have owner-only
access under `~/.local/share/android-signing-backup/`. The online backup job's
keyring contains public keys only. The public-key fingerprint is pinned in
`recipient.txt`. Do not regenerate the encryption key or lose the protected
recovery-key export: a password alone cannot decrypt an archive.

## Restore on a replacement machine

Install GnuPG and tar. Download a complete `.tar.gpg` archive and the `recovery/`
folder from Nextcloud. Retrieve the recovery password from its independent copy.
Work in a private local directory, outside a synced folder:

```bash
umask 077
signing_restore_dir=$(mktemp -d)
mkdir "$signing_restore_dir/gnupg" "$signing_restore_dir/keys"
gpg --homedir "$signing_restore_dir/gnupg" --import /path/to/recovery/protected-recovery-key.asc
gpg --homedir "$signing_restore_dir/gnupg" \
  --output "$signing_restore_dir/keys.tar.gz" \
  --decrypt /path/to/android-signing-TIMESTAMP.tar.gpg
# Enter the BACKUP RECOVERY password when GnuPG asks. Continue only if it succeeds.
tar --extract --gzip --file "$signing_restore_dir/keys.tar.gz" \
  --directory "$signing_restore_dir/keys"
```

Restore the files from `keys/` to `~/.android/keystores/`, preserving mode 0600 and
using mode 0700 for the directory. Do not overwrite existing keys without checking
their identity first. Adjust `storeFile` in the restored Gradle signing properties
if the home directory differs. Confirm the restored keystore opens using its
restored `.password` file; its certificate must match the app's existing signing
certificate. The initial Tuneflow release certificate SHA-256 is:

```
d7c0802510abc9c84188161978c0757917f8ec79a22e17d8a4c622ad2aa08826
```

After restoring, stop the temporary GnuPG agent and remove the temporary plaintext
archive and test directory. Keep the real restored signing keys securely. Reinstall
the backup service and import `recovery/public-key.asc` into its public-only
keyring to resume backups; the protected private key need not be installed there.

## Operations

```bash
# Back up immediately, e.g. after adding or changing an app's signing key.
systemctl --user start android-signing-backup.service
# Check scheduling and the last run.
systemctl --user list-timers android-signing-backup.timer
journalctl --user -u android-signing-backup.service -n 20 --no-pager
```

The executable is `~/.local/bin/signing-key-backup`. Source and unit templates live
in `tools/signing-key-backup.rs` and `scripts/systemd/android-signing-backup.*`.
Its arguments are source directory, local state directory, Nextcloud destination,
and optional retention count (default 12). Change the final service argument to
adjust retention. Edit `OnCalendar` in the timer to change the schedule, then run
`systemctl --user daemon-reload` and restart the timer.

Rebuild and run its failure/retention tests using Rust 1.89 or newer:

```bash
rustc --edition=2024 --test tools/signing-key-backup.rs -o /tmp/signing-key-backup-tests
/tmp/signing-key-backup-tests
rustc --edition=2024 -O tools/signing-key-backup.rs -o /tmp/signing-key-backup
```

Install the binary under `~/.local/bin/` and the unit templates under
`~/.config/systemd/user/`. Set `recipient.txt` to the full recovery public-key
fingerprint; import only the public key into `public-keyring/`. Ensure the source,
state, and sync destination already exist, then validate the units, run an initial
backup and restore test, and enable the timer with `systemctl --user enable --now
android-signing-backup.timer`.

Failed archiving or encryption never prunes existing backups. Encryption writes
only ciphertext to temporary files; the plaintext tar exists in process memory.
A lock prevents overlapping runs. Retention removes only regular files with this
tool's exact archive naming format. Local sync-folder publication is not itself
proof of a completed upload; verify Nextcloud sync before relying on off-machine
recovery. Nextcloud's remote versions/trash can retain pruned ciphertext according
to the server's own policies.
