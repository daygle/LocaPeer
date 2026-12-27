# Security Policy

LocaPeer is a privacy-focused app: location data, messages, and control payloads are end-to-end encrypted before they leave the device. We take security reports seriously and ask that you do too - please **do not** file public issues or open PRs for suspected vulnerabilities.

## Reporting a Vulnerability

Use GitHub's **private vulnerability reporting** to disclose issues confidentially:

**[Report a vulnerability](https://github.com/daygle/LocaPeer/security/advisories/new)**

Only the maintainers can see private reports - nothing is made public until a fix is available.

Please include:

- The affected app version (from Settings → About) and device / Android version
- Clear, minimal steps to reproduce
- A description of the impact and your suggested severity, if you have one
- Where possible, a proof of concept without exposing other users' data

## What to Expect

- **Response time:** this is a small project, so there is no guaranteed response time
- **Status updates:** we'll keep you informed while a fix is in progress
- **Fix & disclosure:** we aim to ship a fix before publicly disclosing, following coordinated disclosure once a patched release is available

## Scope

We're especially interested in issues involving:

- The end-to-end encryption implementation (NIP-44 v2, key handling, Schnorr signatures)
- NIP-59 gift wrapping: the seal and one-time-key wrap, the check that the seal's signer is the event's author, and anything a relay can learn about who talks to whom
- Protocol-version handling (the `lp` tag), e.g. a forged or replayed declaration that hides, or falsely raises, an update notice
- Private key storage and the Android Keystore integration
- Unauthorized access to location data or messages (e.g., replay, cross-contact leakage)
- Privacy controls not being honored (precision modes, pause, retention windows, deletion)

Out-of-scope: phishing, social engineering, or issues in third-party libraries without a clear path to exploitation in this app.

## Security Contact

For anything that cannot go through GitHub (e.g., critical active exploitation), email the maintainer via the contact listed on the [repository profile](https://github.com/daygle/LocaPeer).
