# applicationId move: com.velora.multiclone → com.tiralta.hamzad (0.2.37, vc40)

Owner decision 2026-12-30. Only the applicationId changed; namespace, package and class names stay
`com.velora.multiclone`; signing key unchanged (SHA-256 89b0f117…318fb).

## What this means
- Android sees a **new app**: new uid, empty data. It installs **next to** the old Hamzad, never over it.
- Copies do **not** move by themselves. They move with a «پشتیبان امن» (Safe Backup) file
  `hamzad-safe-<UTC>-<id>.hmzb` saved to a phone folder: the file is encrypted only with the user's
  password; no package name, uid, signature or Keystore key is in it.
- Every provider authority and the generated permission follow the applicationId (`${applicationId}`),
  so both apps can be installed at once (checked in CI: no shared authority/permission).
- The new app never offers the old Hamzad (or itself) as an app to copy (`AppSearch.HAMZAD_IDS`).
- Copies whose app relied on the phone's real hardware Keystore lose those keys (same as a reinstall).

## Proof
- `.github/workflows/appid-migration.yml` (push to `ci/appid-migration`): real 0.2.36 (d8d15b8, old id)
  makes 2 copies with logins + accounts and a Safe Backup file; this commit (new id) installed beside it
  finds the file, restores both copies with their logins, both apps run copies at once, old app
  uninstalled → new copies still work. API 35 and 37.
- First proof: diag/appid-migration run 52742424851 (same code under both ids).
- `build.yml` asserts the debug and release APKs are `com.tiralta.hamzad` and the release versionCode.

## Google Drive (owner, Google Cloud project hamzad-518420) — needed before Drive works in 0.2.37
APIs & Services → Credentials → Create credentials → OAuth client ID → Android:
package `com.tiralta.hamzad`, SHA-1 `40:8A:8F:4B:86:3A:C0:81:3A:A9:BC:63:33:35:36:18:35:DD:B6:2A`
(release key). Keep the existing `com.velora.multiclone` client. Same project ⇒ same Drive
appDataFolder, so Drive backups made by the old app become visible. Until then «اتصال Google Drive» and
auto-restore on Google sign-in fail on the new app; the phone-folder Safe Backup works without it.
Block Store (Google-account backup keyring) is per package: old keyring not visible; the Drive key
escrow / recovery code still opens those backups.

## Owner steps on the phone
1. Old Hamzad: «پشتیبان امن» → choose a phone folder (e.g. Documents/Hamzad) → set/enter the password →
   make a backup now. Check the folder holds a new `hamzad-safe-….hmzb` file.
2. Install the new Hamzad (0.2.37). Both icons are now on the phone; do not delete the old one yet.
3. New Hamzad: «پشتیبان امن» → restore → pick the same folder (or pick the file) → type the password →
   restore all copies.
4. Open each important copy in the new Hamzad and check it is signed in and its data is there.
5. Only then uninstall the old Hamzad (this deletes its copies for good).
