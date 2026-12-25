# Maintainer release procedure

## One-time signing setup

Stable APKs must use the same persistent signing key for every public release. Do not use the ephemeral GitHub Actions debug keystore for public releases.

Create a dedicated Android upload/release keystore locally and keep a secure offline backup. Never commit the keystore or its passwords.

Add these repository Actions secrets:

- `NSSC_RELEASE_KEYSTORE_BASE64`: base64-encoded keystore file.
- `NSSC_RELEASE_STORE_PASSWORD`: keystore password.
- `NSSC_RELEASE_KEY_ALIAS`: key alias.
- `NSSC_RELEASE_KEY_PASSWORD`: key password.

Example encoding command (run locally; do not paste the resulting value into an issue or chat):

```sh
base64 -w 0 nssc-release.jks
```

On macOS, use `base64 < nssc-release.jks | tr -d '\n'`.

The release workflow validates the keystore, alias and password configuration before invoking Gradle. **If the keystore is PKCS12 (the Java default on modern JDKs), `NSSC_RELEASE_KEY_PASSWORD` must be exactly the same as `NSSC_RELEASE_STORE_PASSWORD`.** PKCS12 does not support separate store and private-key passwords; using different values causes Android signing to fail with a decryption / “final block not properly padded” error. If you intentionally need different passwords, create a JKS-format keystore instead and verify it locally first.

The release workflow refuses to publish a tagged release if any signing secret is missing. Development branch builds continue to use the debug signing key.

## Publishing v1.0.0 and later

1. Confirm the intended source commit is on the default branch and CI tests pass.
2. Review the user-facing README, hardware compatibility notes and release notes for accuracy.
3. Update the app version code and version name for the next release.
4. Create and push an annotated tag matching the version, for example `v1.0.1`.
5. The tag workflow runs unit tests, builds a release-signed APK, verifies its APK signature and required native libraries, calculates SHA-256, and creates a GitHub Release.
6. Check the release asset, confirm the signing certificate is the expected persistent certificate, and verify the published SHA-256 before announcing it.

The first stable-key release will not install over development APKs signed with a different ephemeral debug key. Users may need to uninstall the development build first; this removes app-private settings and queue state. Once installed from the stable release, subsequent updates can install in place with the same signing key and a higher version code.
