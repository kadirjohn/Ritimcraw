# Ritimcraw — Feature Expansion Baseline (WP 0.1)

The gate numbers of the untouched `feature-expansion` branch, before any
feature-expansion code. Later WPs compare against these: counts may only
grow, failures stay 0.

| Field | Value |
| --- | --- |
| Date | 2026-12-03 |
| Base commit | `1dd7d83c` (`feature-expansion`: "docs: feature expansion plan + research") |
| Host | macOS, JDK 17 (`/opt/homebrew/opt/openjdk@17`), Apple clang |

## Android gate

`JAVA_HOME=/opt/homebrew/opt/openjdk@17 ANDROID_HOME=/Users/kc4ca/Library/Android/sdk ./gradlew --offline :app:assembleDebug :app:testDebugUnitTest --rerun`

| Metric | Value |
| --- | --- |
| Result | BUILD SUCCESSFUL |
| Unit tests | 5963 |
| Failures / errors / skipped | 0 / 0 / 0 |
| Test classes (result files) | 402 |

## Desktop gate

`JAVA_HOME=/opt/homebrew/opt/openjdk@17 bash tools/build-desktop.sh`

| Metric | Value |
| --- | --- |
| Result | exit 0, `ALL TESTS DONE` |
| doctest `Status: SUCCESS!` lines | 54 |
| `Status: FAILURE` lines | 0 |
| doctest test cases (sum over runs) | 785 |

The SUCCESS count is per binary run; the script runs a few binaries twice
(`test_audio_normalize`, `test_audio_reshape`, `test_dng_sequence`), and
those repeats are counted. Real-clip cases stay off (`RAWEDIT_REALCLIP`
unset), and the film reference gate skips when no local reference exists.

## After WP 0.1

WP 0.1 adds one desktop binary (`test_fixture_writers`, 3 cases) and one
JVM test class (`ProjectFixturesTest`, 1 test). Expected after merge:
Android 5964 tests / 0 failures, desktop 55 SUCCESS lines / 788 cases.
