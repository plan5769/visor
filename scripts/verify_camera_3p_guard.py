from pathlib import Path
import sys

def check(path, must_have, must_not=()):
    s = Path(path).read_text(encoding="utf-8")
    for x in must_have:
        if x not in s:
            sys.exit(f"GUARD FAIL [{path}] missing: {x}")
    for x in must_not:
        if x in s:
            sys.exit(f"GUARD FAIL [{path}] forbidden: {x}")

check(
    "core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/Assistant.kt",
    [
        "val sid = l.sessionOf[interaction].orEmpty()",
        'sendNetEvent(l, m0, voiceComplete(sid, "", listen = false, card = null))',
        'val drop = ThriftWriter().str(1, "TurnEnded").i32(2, 0).i32(3, 1)',
        "EV_KEEP_AIR_SESSION_ALIVE",
        "text.isEmpty() && !listen -> 0L",
    ],
    must_not=["partner && text.isEmpty() && !listen -> listOf(answer, complete)"],
)
check(
    "app/src/main/kotlin/com/macedonga/visor/outside/DeveloperMode.kt",
    [
        "config.send(mapOf(ROBUSTA to on))",
        'log.add("Developer mode: ROBUSTA=$on sent to the glasses")',
    ],
)
print("CAMERA_3P_GUARD_OK")
