# Publishing formwork-report: proposal

formwork-report is ready to be published on Clojars as version 0.1.0, and is **not published**.
Publishing waits for two things: a review of these distribution details, and a check of the
library's public API in the representative projects. A maintainer with their own Clojars
account does the publishing. Nothing in this repository holds or asks for credentials.

## Coordinates

`io.github.mapidentity/formwork-report`, version `0.1.0`.

- **Available** [tested, 2026-12-13]: Clojars returns 404 for this artifact, has no
  `io.github.mapidentity` group, and finds nothing for "formwork". Maven Central was not
  searched. Clojars refuses a group and name that already exist there.
- **The group is verified automatically.** `mapidentity` is a GitHub user account, not an
  organization (the GitHub API says `"type": "User"`). Clojars verifies `io.github.<username>`
  when that user logs in to Clojars with GitHub (Clojars wiki, *Verified Group Names*). An
  organization would instead need a public repository named `clojars-<clojars-username>` and
  the form at clojars.org/verify/group. Clojars accepts a first deploy only into a verified group.
- **Name**: it matches the git dependency the README already documents, so a project can move
  from `:git/url … :deps/root "report"` to `:mvn/version "0.1.0"` without renaming anything.
- **Versioned apart from formwork.** The library's `version` var is the single source; the build
  reads it from there. Its git tags would be `report-v0.1.0`, distinct from formwork's `v0.x.y`.

## What gets published

Built by `bb report:jar` (`report/build.clj`), in `report/target/`:

| file | content |
|---|---|
| `formwork-report-0.1.0.jar` | `formwork/report.clj` (source; nothing is AOT-compiled), `META-INF/LICENSE` (MIT), `META-INF/maven/io.github.mapidentity/formwork-report/pom.xml` and `pom.properties`, a two-line manifest |
| `formwork-report-0.1.0.pom` | group, artifact, version, description, URL, MIT license, SCM (`report-v0.1.0` tag), **no dependencies** |

- **No dependencies, not even Clojure.** Consumers bring their own Clojure 1.10+ or Babashka.
  Declaring `org.clojure/clojure` would make tools resolve a Clojure version for projects that
  already have one.
- **Reproducible.** Entries go in a fixed order, and every timestamp is the time of the last
  commit that touched `report/` (or `SOURCE_DATE_EPOCH`). The manifest holds no machine details.
  `bb report:check-jar` builds twice and compares the bytes, and prints both SHA-256 values
  [tested]. The same commit gives the same bytes, so anyone can rebuild a published version and
  compare it.
- **Validated as a Maven artifact.** `bb report:check-jar` copies the jar and pom into a
  temporary file-based Maven repository and resolves `io.github.mapidentity/formwork-report
  {:mvn/version "0.1.0"}` from it with the Clojure CLI. It then runs the library's tests against
  the resolved jar on the JVM, and against the jar on the classpath in Babashka: 14 tests and
  57 assertions pass on each [tested].
- **Clojars' checks, against this pom** [read: Clojars wiki, *Pushing*]:
  - a license: present;
  - a verified group: automatic, as above;
  - the URL's group, name and version match the pom's: the deploy command below uses the pom;
  - not a redeploy of a non-SNAPSHOT version: it is the first;
  - a jar for jar packaging: present;
  - no unstable dependency versions: there are none;
  - signatures: not required, and none are uploaded.

## How to publish (when decided)

1. Log in to clojars.org with GitHub as the `mapidentity` account; the group becomes verified.
2. Create a deploy token at clojars.org/tokens. It cannot be scoped to the artifact before the
   first deploy, so make it single-use or set an expiry, and keep it in your own credential
   store.
3. From a clean checkout at the commit to publish, run `bb test:report`, then
   `bb report:check-jar`, and note the hashes.
4. Deploy with any Maven-compatible client, for example
   [deps-deploy](https://github.com/slipset/deps-deploy). Pass the built jar and pom, with
   `CLOJARS_USERNAME` and `CLOJARS_PASSWORD` (the token) set in your own shell:
   `clojure -Sdeps '{:deps {slipset/deps-deploy {:mvn/version "RELEASE"}}}' -X deps-deploy.deps-deploy/deploy :installer :remote :artifact '"report/target/formwork-report-0.1.0.jar"' :pom-file '"report/target/formwork-report-0.1.0.pom"'`
   (pin deps-deploy's version when you do it).
5. Tag the commit `report-v0.1.0` and push the tag.
6. Download the published jar, compare its SHA-256 with step 3, and resolve it from a fresh
   project.
7. In `report/README.md`, replace the git dependency with the Clojars coordinates.

## Before publishing: what to validate

- **The API in the representative projects.** conj-2026 and parens-to-production use `watching!`,
  `load!`, `batch` (conj), `pointed!` and `sessions`, through their own loaders and inspectors
  (`examples/loop`). Not yet exercised outside formwork's tests: `loaded!` and `failed!` (loaders
  that report after the fact), `check!`, and `show!` from a developer's REPL. Once a version is
  published, changing a name or an argument is a breaking change.
- **The names.** `pointed!` and `show!` describe the developer's act, and `load!` wraps the
  project's own load. Review them before 0.1.0 is fixed.
- **The protocol version.** Every line says version 1. Readers skip lines of versions they do
  not know, so the library and formwork must change versions together, and the README says so.

## Not decided here

- whether to publish at all before formwork's 0.4.0, which is the first formwork version that
  reads these reports;
- cljdoc: it builds documentation from the published jar and the SCM tag, and needs nothing
  further.
