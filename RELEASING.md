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
   bb test && bb test:integration && bb test:report && bb test:pi
   clj-kondo --lint src test report/src report/test
   ```
   `bb test:pi` needs Node.js and Pi installed (`PI_PACKAGE` points at Pi's package if npm
   cannot find it); `bb test:report` uses git and, for its JVM half, the Clojure CLI. CI
   (`.github/workflows/test.yml`) runs the unit, end-to-end and library tests on Linux and
   macOS, and the Pi extension tests on Linux, without any model.
2. **Version**: the same number in `resources/formwork/VERSION`, `package.json`,
   `.claude-plugin/plugin.json` and `report/src/formwork/report.clj` (`version`)
   (`test/formwork/package_test.clj` checks this). Claude Code installs an update only when
   this number changes.
3. **CHANGELOG.md**: the section for the version, with the date, its breaking changes and known
   limitations.
4. **Plugin**: `claude plugin validate .` passes.
5. **Overhead** (when hooks or the snapshot changed): `bb test/perf/overhead.clj`. Compare with
   `docs/DESIGN.md` §6.
6. **Tag** the release commit with an annotated tag `vX.Y.Z` and push the tag. A published tag
   is never moved: a mistake found after tagging goes into the next release. Pinned installs
   and the reporting library use it:
   - `pi install git:github.com/mapidentity/formwork@vX.Y.Z`
   - `claude plugin marketplace add mapidentity/formwork#vX.Y.Z`
   - `formwork-report`: `{:git/url "https://github.com/mapidentity/formwork.git" :git/tag
     "vX.Y.Z" :git/sha "<7 characters>" :deps/root "report"}`. Releasing formwork releases the
     library; there is no other step, registry or version.
7. **The library's coordinate.** The Clojure CLI and Babashka need the tag's commit SHA next to
   the tag, and a commit cannot contain its own SHA. So the tagged documents show `"SHA"` with
   where to find it, and right after tagging one commit on `main` puts the 7-character SHA
   (`git rev-parse --short=7 vX.Y.Z^{commit}`) into README.md, report/README.md, the release
   notes and the example patches. Then resolve that exact coordinate from GitHub with empty
   caches, on the JVM and in Babashka. That commit changes documentation only; the tag stays
   where it is.
8. **Release notes** in `docs/releases/vX.Y.Z.md`: the description (below), the CHANGELOG
   section with its links pointing at the tag, and the pinned install commands.
9. **GitHub Release** from that file, with your own GitHub login (never a token taken from
   another application). With the [GitHub CLI](https://cli.github.com), after `gh auth login`:
   ```sh
   gh release create vX.Y.Z --repo mapidentity/formwork --verify-tag --latest \
     --title "formwork X.Y.Z" --notes-file docs/releases/vX.Y.Z.md
   ```
   Or in the browser: open `https://github.com/mapidentity/formwork/releases/new`, choose the
   existing tag `vX.Y.Z`, title it `formwork X.Y.Z`, paste the file's content as the
   description, leave "Set as a pre-release" unchecked and "Set as the latest release"
   checked, and publish. (Pre-1.0 versions are ordinary releases. GitHub's pre-release flag is
   for versions like `-rc.1`.)
10. **Install from GitHub** once with each harness and run `formwork doctor`; update a
   pinned install of the previous release to the new one.

## Description

One sentence, the same in the README's first paragraph, `package.json`,
`.claude-plugin/plugin.json` (followed by "Needs Babashka."), `.claude-plugin/marketplace.json`,
the release notes and the repository's description on GitHub (repository settings, or
`gh repo edit mapidentity/formwork --description "…"`):

> Formwork is a lightweight, model- and harness-agnostic tooling layer that provides AI coding
> agents with automatic Clojure syntax repair, project-aware diagnostics, and bounded execution.

## License

formwork is MIT-licensed ([LICENSE](LICENSE)). The license is declared in `package.json` and
`.claude-plugin/plugin.json`.

formwork bundles no third-party code. clj-kondo, cljfmt (EPL-1.0) and zprint (MIT) are fetched
by `formwork setup`, and Babashka (EPL-1.0) provides the libraries formwork uses at run time.
`formwork-report` (`report/`) is part of this repository and its MIT license, and has no
dependencies. Keep it that way, or add the third-party notices with whatever is bundled.
