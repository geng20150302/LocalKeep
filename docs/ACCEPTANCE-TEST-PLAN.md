# LocalKeep acceptance and regression test plan

This plan separates source/CI checks from device acceptance. A green GitHub Actions build proves compilation and packaging only; it does not prove Android provider behavior or successful restoration on a real device.

## Test environment

- Primary target: Android 16 / API 36.
- Exercise both internal shared storage and, where available, removable SD / USB OTG storage.
- Keep a disposable test dataset and a second device/account where practical.
- Never use the only copy of personal data for restore testing.
- Record app version, Android build, storage provider, selected item count, result, and exported LocalKeep diagnostic log. Do not attach personal backup archives or contact contents to public issues.

## P0 — Backup container and file restore

| Case | Procedure | Expected result |
|---|---|---|
| F-01 | Back up one small file | A completed ZIP and manifest are created; item count, byte count and SHA-256 agree. |
| F-02 | Back up mixed file types and Unicode / long names | Names and MIME metadata survive preview and restore; no path traversal or overwrite. |
| F-03 | Back up a file larger than 4 GB where the provider and filesystem support it | Streamed copy completes without loading the file into memory; no fixed 8 GB application cap. |
| F-04 | Remove read permission or disconnect the source during backup | Operation reports failure; incomplete output is not presented as a completed archive. |
| F-05 | Terminate the app/process during backup | Inspect the destination for an incomplete artifact; it must not be mistaken for a completed backup. |
| F-06 | Modify one ZIP payload byte and verify | Verification fails with a useful integrity error. |
| F-07 | Remove manifest / duplicate an entry / add an unsafe path | Verification rejects the archive. |
| F-08 | Restore into an empty folder | Every file is restored and SHA-256 matches. |
| F-09 | Restore where same-name files already exist | Existing files remain unchanged; restored files receive safe unique names. |
| F-10 | Force a write failure partway through restore | Newly created files from that restore attempt are rolled back where provider capabilities allow; existing files remain untouched. |

## P0 — Contacts

| Case | Procedure | Expected result |
|---|---|---|
| C-01 | Export contacts containing multiple phone numbers and email addresses | Every supported value and its type is represented in UTF-8 vCard 3.0. |
| C-02 | Include Chinese names, phonetic names, company, title, nickname, website, IM, note and local group membership | Supported fields round-trip; unsupported provider-specific fields are clearly documented. |
| C-03 | Import the exported vCard into a disposable contact store | Contacts and supported fields are restored; local groups are recreated and linked. |
| C-04 | Import the same vCard a second time | Existing contacts are skipped by the documented phone/email duplicate heuristic. |
| C-05 | Deny READ_CONTACTS / WRITE_CONTACTS | Operation stops before reading or modifying contacts and reports the missing permission. |
| C-06 | Simulate a provider query failure while exporting group membership | Export fails explicitly rather than silently omitting group data. |
| C-07 | Import malformed, truncated, non-UTF-8 or unsupported quoted-printable vCard | Import rejects the file before partial contact creation. |
| C-08 | Provider rejects one contact during a multi-contact import | Failure count is accurate; successful contacts are reported separately. Check whether any newly created empty local groups remain. |

## P1 — APK backup and install

| Case | Procedure | Expected result |
|---|---|---|
| A-01 | Load app list, search by visible app label, select a subset | UI shows app labels, not package names; only selected apps are exported. |
| A-02 | Select an app with base + split APKs | All APK parts appear in one app group and one manifest record set. |
| A-03 | Cancel a running backup | Worker stops promptly, cleans up the incomplete archive where possible, and reports cancellation. |
| A-04 | Kill the process / reboot during APK backup | Any leftover output is visibly incomplete and cannot pass archive preview validation. |
| A-05 | Remove an app after selecting it but before backup | Backup fails clearly and does not claim all selected apps were exported. |
| A-06 | Corrupt an APK entry or manifest | Preview rejects the archive before restore/install. |
| A-07 | Restore APK files to a user-selected folder | Every restored APK is re-hashed; no existing file is overwritten. |
| A-08 | Install a split-APK app | Base and split APKs are submitted in one PackageInstaller session; Android presents the final confirmation. |
| A-09 | Test signature mismatch, downgrade and insufficient storage | Android rejection is surfaced accurately; no claim of successful installation. |

## P1 — Progress, cancellation and lifecycle

- Every long-running operation displays a pinned overall progress indicator beneath the status area.
- Each selectable backup/restore category displays its own item-level progress and current item where applicable.
- Progress is monotonic, bounded, and reaches 100% only after finalization succeeds.
- Unknown source sizes show indeterminate/processed-byte progress rather than a misleading percentage.
- Background APK work continues under WorkManager and reports state through the notification.
- Returning to the app reconstructs the active task state from WorkManager; stale progress must not be shown as an active task.
- Repeated taps cannot enqueue duplicate work or start conflicting operations.
- Cancellation is not reported as success; cleanup failures are visible in the result.

## P1 — Android permissions and storage providers

- Test SAF providers that support and do not support persistent URI grants.
- Test providers that do not support document rename/delete operations.
- Test storage full, read-only destination, USB disconnect, permission revocation and provider process death.
- Verify no broad storage permission or root access is required.
- Verify backup data remains at the user-selected destination and is not uploaded automatically.

## P2 — Diagnostics and privacy

- Export logs locally and inspect for contact names, phone numbers, SMS contents, backup filenames and access tokens.
- Confirm diagnostic upload requires an explicit user action and confirmation.
- Confirm the GitHub token is not written to LocalKeep logs or backup archives.
- Confirm upload failures preserve local logs and provide a useful HTTP error.
- Review every new diagnostic event for data minimization before release.

## Release gate

Do not label a build production-ready until:
1. CI build and static checks pass.
2. P0 file and contact cases pass on the target Android device.
3. APK subset backup, split restore and PackageInstaller handoff pass on-device.
4. Process-death, storage-full and permission-revocation cases have recorded results.
5. No unresolved data-loss or silent-partial-backup defect remains.

Record each result with the build commit SHA. A failed or untested case remains explicitly open; do not infer device success from CI.
