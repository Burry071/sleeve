## What this changes

<!-- One or two sentences: what does the user see differently? -->

## Why

<!-- The root cause, not the symptom. Name the file or the bug if you know it. -->

## Rules this keeps

<!-- The plain-word rules a reviewer should check this against. Pick from AGENTS.md or write your own. Examples:
- A bot check never shows the rate-limit copy.
- A failed card has one filled retry control.
- No URL query or cookie lands in a stored failure.
-->

## How a reviewer can check it

<!-- Real commands with the real counts you saw, then phone steps someone else can repeat. -->

```
./gradlew :app:testGenericDebugUnitTest   # N tests, 0 failures
./gradlew :app:lintGenericDebug           # passes
python3 -m unittest discover -s scripts -p "test_*.py"   # N tests, OK
```

On a phone (device, Android version):

1. 

## Screens

<!-- Before and after shots, or "none". Hide private links, accounts, and cookies. -->

## Checklist

- [ ] Commits use Conventional Commits (`fix:`, `feat:`, `docs:`).
- [ ] JVM tests, Python tests, and lint pass, and the counts are above.
- [ ] New behavior has a test. If it can't, I say why and what I checked by hand.
- [ ] UI uses Material 3 tokens and plain copy (see `docs/design.md`).
- [ ] No tracking, and no network call the user didn't ask for.
- [ ] I list what I did NOT run: R8 (`assembleGenericRelease`), on-device checks, anything else.
