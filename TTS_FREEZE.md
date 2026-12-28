# TTS Freeze & Separation Rules

## Protected files
- `core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/LocalTts.kt`
- `core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/Voice.kt`
- `core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/EdgeTts.kt`

## Locked invariants
- Supertonic `defaultNumSteps >= 5` and hard runtime/UI floor `5`.
- No `THREAD_PRIORITY_URGENT_AUDIO` and no automatic `isContinuation -> 3` downgrade.
- Per-sentence synthesis via `splitSupertonicSentences()` + `joinSentenceFloats()`.
- Single preview path via `LocalTtsManager.preview()` (no duplicate `AudioTrack` in `LIVE_VOICE_LOCAL`).
- `warmFallbackPhrasesAsync()` waits via `delay()` before calling `LocalTtsManager.synthesize()`.

## Workflow
- Feature commits (nav, live, brain, headset mic, phone line) must never touch protected TTS files or TTS sections in shared files.
- Intentional TTS commits must be isolated and run with:
  `ALLOW_TTS_EDIT=1 git commit -m "fix(tts): <summary>"`
- Run checks manually anytime:
  `python3 scripts/check_tts_freeze.py --invariants`
