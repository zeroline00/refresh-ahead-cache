# Releasing

A release is made by merging the release pull request that release-please keeps open. The `publish` job then
uploads the signed artifacts to the Central Portal. **Nothing is public on Maven Central until you press
Publish there.** A published version can never be changed or deleted.

## One-time setup

Keep the token and the private key out of chats, issues and files in this repository.

1. Sign in at <https://central.sonatype.com> with the GitHub account `zeroline00`. Check that the namespace
   `io.github.zeroline00` is listed as verified under *Namespaces*.
2. Create a user token (*Account → Generate User Token*).
3. Create a signing key and publish the public half:

   ```bash
   brew install gnupg
   gpg --full-generate-key                       # RSA 4096, with a passphrase
   gpg --list-secret-keys --keyid-format=long    # note the key id
   gpg --keyserver keyserver.ubuntu.com --send-keys <key-id>
   ```

4. Store four secrets in the repository. Each command asks for the value or reads it from the pipe, so it is
   not left in your shell history:

   ```bash
   gh secret set MAVEN_CENTRAL_USERNAME
   gh secret set MAVEN_CENTRAL_PASSWORD
   gpg --export-secret-keys --armor <key-id> | gh secret set SIGNING_KEY
   gh secret set SIGNING_KEY_PASSWORD
   ```

## Each release

1. Merge the release pull request.
2. Wait for the `publish` job, then open *Deployments* in the Central Portal.
3. Check the files and press **Publish**. It takes some minutes to appear on Maven Central.

To look at what would be uploaded, without any account or key: `./gradlew publishToMavenLocal`.
