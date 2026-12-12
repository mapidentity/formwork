# Releasing formwork

## Versioning

formwork uses semantic versioning, with the pre-1.0 rules:

| release | for |
|---|---|
| patch (0.2.x) | bug fixes and compatible maintenance |
| minor (0.x.0) | new functionality, and changes that may be incompatible: interfaces, configuration keys, integration behaviour, optional capabilities |
| 1.0.0 | only once the public interfaces and the architecture have settled |

Every incompatible change is listed under **Breaking** in [CHANGELOG.md](CHANGELOG.md), with what
users have to do, even before 1.0.

`main` is what users get: Pi installs follow it unless pinned, and the Claude Code plugin updates
when the version number changes. Work happens on branches, and `main` receives finished changes.

## Checklist

1. **Tests**, on a machine with Babashka and clj-kondo:
   ```sh
   bb test:setup    # once: the cljfmt and zprint libraries the formatting tests use
   bb test && bb test:integration && bb test:pi
   clj-kondo --lint src test
   ```
   `bb test:pi` needs Node.js and Pi installed (`PI_PACKAGE` points at Pi's package if npm
   cannot find it). CI (`.github/workflows/test.yml`) runs the unit and end-to-end tests on Linux
   and macOS, and the Pi extension tests on Linux, without any model.
2. **Version**: the same number in `resources/formwork/VERSION`, `package.json` and
   `.claude-plugin/plugin.json` (`test/formwork/package_test.clj` checks this). Claude Code
   installs an update only when this number changes.
3. **CHANGELOG.md**: the section for the version, with the date, its breaking changes and known
   limitations.
4. **Plugin**: `claude plugin validate .` passes.
5. **Overhead** (when hooks or the snapshot changed): `bb test/perf/overhead.clj`. Compare with
   `docs/DESIGN.md` §6.
6. **Tag** the release commit `vX.Y.Z`, push the tag, and publish the changelog section as the
   GitHub release notes. Pinned installs use the tag:
   - `pi install git:github.com/mapidentity/formwork@vX.Y.Z`
   - `claude plugin marketplace add mapidentity/formwork#vX.Y.Z`
7. **Install from GitHub** once with each harness and run `formwork doctor`.

## License

formwork is MIT-licensed ([LICENSE](LICENSE)). The license is declared in `package.json` and
`.claude-plugin/plugin.json`.

formwork bundles no third-party code. clj-kondo, cljfmt (EPL-1.0) and zprint (MIT) are fetched
by `formwork setup`, and Babashka (EPL-1.0) provides the libraries formwork uses at run time.
Keep it that way, or add the third-party notices with whatever is bundled.
