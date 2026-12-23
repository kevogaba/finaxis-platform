# CI Dependency Cache

CI downloads the build's dependencies once per set of versions. Every lint, test and Qodana job
restores that set and downloads nothing it already holds.

## Why

Maven Central limits requests by IP address, and GitHub's runners share addresses. A burst of
downloads is answered with `429 Too Many Requests`. The Plugin Portal redirects to Maven Central
for plugins it does not host, and Gradle reports a 429 there as a missing plugin:

```text
Plugin [id: 'org.jooq.jooq-codegen-gradle', version: '...'] was not found
```

A cold build makes about 2,000 downloads. Before this cache, three things repeated them:

- `setup-gradle` writes its cache only on the default branch, where only the image build runs, so
  what only lint and tests resolve was never cached.
- Qodana runs Gradle in its own container and never saw the runner's cache: about 1,340 downloads
  a run. Its own cache is keyed by branch and commit, so it did not help a new branch either, and
  its 1.1 GB per push evicted shared entries from the repository's 10 GB.
- GitHub's automatic dependency submission resolved everything on every push to every branch. GitHub
  denies its cache write on `main`, so each branch downloads the whole set for itself and saves its
  own 437 MB copy per set of versions, which no other branch can read.

## How it works

- `.github/actions/gradle-dependencies` holds the key and the paths, once. The key is a hash of
  `gradle-wrapper.properties`, `libs.versions.toml`, `build.gradle.kts` and
  `settings.gradle.kts`. The paths are the downloaded modules and the Gradle distribution.
- `.github/workflows/dependency-cache.yml` fills the entry. It is the first job of
  `static-analysis-and-tests.yml` on a branch and of `dependency-submission.yml` on `main`. If the
  key exists it stops after the lookup. If not, it restores the closest set, downloads what is
  missing with `./gradlew resolveDependencies` and the two Spotless tasks, and saves. A rate-limited
  attempt is repeated and keeps its progress. `resolveDependencies` fails, naming the dependency
  and the reason, when anything is missing: an incomplete set must never be saved, because every
  later run would restore it.
- The other jobs only restore. A branch reads its own entries and `main`'s, never a sibling's,
  which is why `main` fills the cache too.
- Qodana's container uses `gradle` in its cache directory as its Gradle home, so the job moves the
  restored files there. Qodana's own cache is off.

The production image build (`container-image.yml`) does not use this cache.

## Why this option

Three were compared. The tool is the smaller half of the fix: whichever is used, something has to
resolve the lint and test dependencies on `main`, and Qodana's container has to receive them.

| | `actions/cache` (chosen) | `gradle/actions/setup-gradle` | `burrunan/gradle-cache-action` |
|---|---|---|---|
| Version compared | v6.1.0 | v6.5.0 | v3.0.3 |
| Key | a hash of the files we name | job and commit; dependencies stored apart by content | a hash of build files and every `*.properties` |
| Unchanged versions | one exact hit, nothing saved | a small entry per commit on `main` | an exact hit, unless a properties file changed |
| Changed versions | re-saves the whole set | re-saves the dependency entry | saves only a layer of changes |
| Task outputs | not shared | shared | shared, through a local proxy |
| Unused files | kept until `v1` is raised | cleaned up | not compared |
| Licence and owner | MIT, GitHub | caching is proprietary, free for public repositories; Gradle | MIT, mostly one maintainer |

`actions/cache` was chosen because the key says exactly when a download may happen, one job can
fill the entry for all the others, and the entry is plain files that can be moved into Qodana's
container. What it costs:

- **We own the fill.** `setup-gradle` caches whatever a job used. Here a tool that resolves its own
  dependencies has to be added to the fill command.
- **No shared task outputs.** The runs measured reused one task per job this way, so little is lost.
- **Bigger saves and slow growth.** A version change stores the whole set again, and old versions
  stay in it. About ten commits in 60 days changed a file in the key.
- **One more job before the others**, which only looks up the key when nothing changed.

`setup-gradle` stays in the jobs, with `cache-provider: external`, to validate the wrapper and
report the build.

## Working with it

- **A dependency version changes:** nothing to do. The key changes and the first job refills it.
- **A new plugin or tool resolves its own dependencies:** if no project configuration names them,
  `resolveDependencies` misses them, as it does Spotless's formatters. Add a cheap task that
  resolves them to the fill command.
- **Check that the fill is complete:** fill an empty Gradle home, then run the CI tasks offline. A
  missing dependency fails with `No cached version of ... available for offline mode`.

  ```bash
  export GRADLE_USER_HOME="$(mktemp -d)"
  ./gradlew --no-daemon resolveDependencies spotlessKotlinGradle spotlessJava
  ./gradlew --no-daemon --offline check bootJar -x test
  ```

- **Discard every entry:** raise `v1` in the action's key and restore key. An entry starts from the
  closest earlier one, so it slowly collects versions the build no longer uses.

## Dependency submission

`.github/workflows/dependency-submission.yml` sends the resolved dependencies, indirect ones
included, to GitHub's dependency graph, which Dependabot alerts read. It runs on `main` only,
because alerts come from the default branch, and it restores this cache; its own plugin is the
only thing it always downloads.

Keep GitHub's automatic dependency submission off (repository settings, Advanced Security): with
both on, every dependency is submitted twice, the repeated downloads return, and its copies count
against the repository's 10 GB, where they evict this cache.

An evicted entry costs one refill, not a failure. If the `Dependencies / Fill` job keeps logging
`Cache not found` although no version changed, something else is filling the 10 GB: look at the
repository's cache list (Actions, Caches).
