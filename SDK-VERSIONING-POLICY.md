# SDK Versioning Policy

## Versioning Scheme

The Polar BLE SDK uses semantic versioning: `MAJOR.MINOR.PATCH`.

- **MAJOR**: Breaking API changes or significant architectural changes.
- **MINOR**: New features and backwards-compatible changes.
- **PATCH**: Bug fixes and high-priority security patches.

## Platform Dependency Versioning

When the SDK updates its minimum required platform or runtime versions, this is treated as follows:

| Change Type | Minimum Support | Treatment |
|---|---|---|
| Minimum Android version increase | Official Google security support | MAJOR release |
| Minimum iOS version increase | Official Apple security support | MAJOR release |
| Minimum Java / Kotlin version | LTS and active support versions | MAJOR release |
| Minimum Swift version | Official Apple support | MAJOR release |

**Rationale**: SDK security support depends on platform security support. Raising minimum versions aligns SDK support scope with platform lifecycle.

### Major OS Version Support

The SDK supports the current and two most recent major OS versions for routine maintenance.

| Support Type | Scope |
|---|---|
| Active OS version | Bug fixes, security patches, technical support |
| Previous OS version (-1) | Critical security fixes, critical bug fixes |
| Previous OS version (-2) | Security fixes only if minimal effort; best-effort technical support |
| Older OS versions | Out of scope; users must upgrade to supported version |

## Third-Party Dependency Changes

Non-platform dependencies follow these rules:

- **Major version updates** of dependencies: MAJOR release (breaking API changes expected).
- **Minor and patch updates**: MINOR or PATCH release (backwards compatible).
- **Dependency removal or replacement**: MAJOR release (requires migration).

## Internal vs User-Handled Scope

**Polar handles internally:**
- Core BLE communication and device connectivity
- Protobuf protocol encoding and decoding
- Platform-specific native bridge implementation
- SDK API design and documentation
- Security patches and critical bug fixes
- Test coverage and quality assurance

**SDK users handle:**
- App-level error handling and reconnection logic
- Feature gating and device capability checking
- Background sync, offline data handling, and local storage
- Platform-specific permission requests and lifecycle management
- Device selection and pairing workflows
- Forked SDK customizations and maintenance

## Breaking Changes

### Source compatibility between versions

Every minor SDK release must be source-compatible for iOS and source/binary-compatible for Android. Public APIs may be added and deprecated in minor releases but not removed or changed incompatibly. Removals and incompatible signature changes are reserved for major releases. Existing applications should compile without code changes when moving to next minor version. Following conventions by apps should be followed to keep source compatibility:

* Additional enumeration type values may be introduced in future minor releases. Use `@unknown default` in Swift, and `else -> ...` in Kotlin to handle the unknown enumeration type values until explicit handling is added.

### Notice Period

Polar announces breaking changes at least **two (2) minor releases before a MAJOR release**. For example, changes planned for 7.0 must be announced no later than 6.1, leaving 6.1 and 6.2 for users to test deprecation paths and prepare migration.

### Minimum OS targets

Breaking changes due updating minimum OS targets required by latest development tools on platforms -- Xcode tools for iOS, Android Studio tools for Android -- may be released as major SDK releases also without prior announcements by Polar. 
Follow Apple and Google announcements on these types of changes to prepare for possible minimum platform OS updates that follow platform OS and toolchain releases. 



## Feature Announcement

New features are announced at release time via:
- Release notes on [GitHub releases](https://github.com/polarofficial/polar-ble-sdk/releases)
- Migration guides (for breaking changes)
- Updated documentation

New features are not publicly announced before release.

## Platform Feature Parity

The SDK aims for feature parity between iOS and Android platforms within a single MAJOR version. If parity is not possible (due to platform limitations), this is documented in:
- Release notes
- Feature-specific documentation
- Known Issues list

Platform-specific limitations are noted in API documentation (KDoc / doc-comments).

## Release Information

All version releases are published at:  
**[https://github.com/polarofficial/polar-ble-sdk/releases](https://github.com/polarofficial/polar-ble-sdk/releases)**

Each release includes:
- Version number and release date
- New features and improvements
- Bug fixes and security patches
- Known issues
- Updated minimum platform and dependency versions
- Migration guide (if applicable for breaking changes)
- Links to API reference and documentation related to notable changes and updates

## Associated Materials

SDK support documentation and related materials, including this policy, can be updated by Polar separately from SDK releases.

---

**Last updated**: 2026-12-08  
**Policy Version**: 1.1
