#!/usr/bin/env python3
"""Static TTS regression guard and commit-separation checker."""
import os
import re
import subprocess
import sys
from pathlib import Path

PROTECTED_TTS_FILES = {
    "core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/LocalTts.kt",
    "core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/Voice.kt",
    "core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/EdgeTts.kt",
}
SHARED_TTS_FILES = {
    "core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/Assistant.kt",
    "core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/AssistantConfig.kt",
    "app/src/main/kotlin/com/macedonga/visor/settings/AssistantSettings.kt",
}
UNRELATED_FEATURE_FILES = {
    "core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/Navigation.kt",
    "core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/LiveAi.kt",
    "core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/LiveModelSession.kt",
    "core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/HeadsetMic.kt",
    "core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/Brain.kt",
    "app/src/main/kotlin/com/macedonga/visor/phone/PhoneLine.kt",
}
SENSITIVE_RX = re.compile(
    r"(LocalTtsManager|StreamingOpusEncoder|deliverChunkedStreaming|"
    r"synthesizeChunkPcm|warmFallbackPhrasesAsync|localTtsNumSteps|LIVE_VOICE_LOCAL)"
)
TTS_SCOPE_RX = re.compile(r"^(fix|feat|perf|refactor|test|chore)\(tts\):")
NEXT_FUN_RX = re.compile(r"\n    (?:private |internal |protected |override )?(?:suspend )?fun ")


def strip_kt_comments(src: str) -> str:
    out = []
    i, n = 0, len(src)
    while i < n:
        c = src[i]
        nx = src[i + 1] if i + 1 < n else ""
        if c == "/" and nx == "/":
            j = src.find("\n", i + 2)
            if j == -1:
                break
            out.append("\n")
            i = j + 1
        elif c == "/" and nx == "*":
            j = src.find("*/", i + 2)
            i = n if j == -1 else j + 2
        elif src.startswith('"""', i):
            j = src.find('"""', i + 3)
            end = n if j == -1 else j + 3
            out.append(src[i:end])
            i = end
        elif c == '"':
            j = i + 1
            while j < n:
                if src[j] == "\\":
                    j += 2
                elif src[j] == '"':
                    j += 1
                    break
                else:
                    j += 1
            out.append(src[i:j])
            i = j
        elif c == "'":
            j = i + 1
            while j < n:
                if src[j] == "\\":
                    j += 2
                elif src[j] == "'":
                    j += 1
                    break
                else:
                    j += 1
            out.append(src[i:j])
            i = j
        else:
            out.append(c)
            i += 1
    return "".join(out)


def check_invariants() -> list[str]:
    errs = []
    lt_path = Path("core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/LocalTts.kt")
    lt = strip_kt_comments(lt_path.read_text(encoding="utf-8"))
    if "THREAD_PRIORITY_URGENT_AUDIO" in lt:
        errs.append("LocalTts.kt: THREAD_PRIORITY_URGENT_AUDIO 사용 금지")
    if re.search(r"isContinuation\s*->\s*3\b", lt):
        errs.append("LocalTts.kt: isContinuation -> 3 스텝 강등 금지")
    if re.search(r"\bval\s+defaultNumSteps\s*:\s*Int\s*=\s*[1-4]\b", lt):
        errs.append("LocalTts.kt: LocalTtsPack defaultNumSteps 기본값은 5 이상이어야 함")
    sup_blocks = 0
    def _iter_packs(src: str):
        idx = 0
        marker = "LocalTtsPack("
        while True:
            pos = src.find(marker, idx)
            if pos < 0:
                break
            i = pos + len(marker)
            depth = 1
            n = len(src)
            while i < n and depth > 0:
                c = src[i]
                if c == '"':
                    i += 1
                    while i < n:
                        if src[i] == "\\":
                            i += 2
                        elif src[i] == '"':
                            i += 1
                            break
                        else:
                            i += 1
                elif c == "(":
                    depth += 1
                    i += 1
                elif c == ")":
                    depth -= 1
                    i += 1
                else:
                    i += 1
            yield src[pos + len(marker) : i - 1]
            idx = i

    for body in _iter_packs(lt):
        if "LocalTtsArch.SUPERTONIC" in body:
            sup_blocks += 1
            m_st = re.search(r"\bdefaultNumSteps\s*=\s*(\d+)", body)
            if not m_st or int(m_st.group(1)) < 5:
                got = m_st.group(1) if m_st else "missing"
                errs.append(f"LocalTts.kt: SUPERTONIC defaultNumSteps={got} (최소 5 필요)")
    if sup_blocks < 2:
        errs.append(f"LocalTts.kt: SUPERTONIC pack 확인 실패 (count={sup_blocks})")
    if "if (pack.arch == LocalTtsArch.SUPERTONIC) 5" not in lt:
        errs.append("LocalTts.kt: Supertonic 최소 스텝 5 하한선 누락")
    for fn in ("fun splitSupertonicSentences(", "fun joinSentenceFloats("):
        if fn not in lt:
            errs.append(f"LocalTts.kt: 문장 분리 합성 함수 누락 ({fn})")

    cfg_path = Path("core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/AssistantConfig.kt")
    cfg = strip_kt_comments(cfg_path.read_text(encoding="utf-8"))
    if re.search(r"\blocalTtsNumSteps\s*:\s*Int\s*=\s*[0-4]\b", cfg):
        errs.append("AssistantConfig.kt: localTtsNumSteps 기본값은 5 이상이어야 함")

    set_path = Path("app/src/main/kotlin/com/macedonga/visor/settings/AssistantSettings.kt")
    st = strip_kt_comments(set_path.read_text(encoding="utf-8"))
    if re.search(r"\blocalTtsNumSteps\s*=\s*[0-4]\b", st):
        errs.append("AssistantSettings.kt: localTtsNumSteps 초기화/할당값은 5 이상이어야 함")
    if re.search(r"\bvalueRange\s*=\s*[0-4]f\.\.12f", st):
        errs.append("AssistantSettings.kt: 품질 스텝 슬라이더 하한은 5f 이상이어야 함")
    idx_live = st.find("previewing = LIVE_VOICE_LOCAL")
    if idx_live >= 0:
        m_end = NEXT_FUN_RX.search(st, idx_live + 10)
        block = st[idx_live : m_end.start() if m_end else len(st)]
        if "LocalTtsManager.preview(" not in block:
            errs.append("AssistantSettings.kt: LIVE_VOICE_LOCAL 미리듣기는 LocalTtsManager.preview()를 사용해야 함")
        if "AudioTrack.Builder(" in block:
            errs.append("AssistantSettings.kt: LIVE_VOICE_LOCAL 중복 AudioTrack 재생 코드 금지")

    asst_path = Path("core/assistant/src/main/kotlin/com/macedonga/visor/core/assistant/Assistant.kt")
    asst = strip_kt_comments(asst_path.read_text(encoding="utf-8"))
    idx_warm = asst.find("fun warmFallbackPhrasesAsync(")
    if idx_warm >= 0:
        m_end = NEXT_FUN_RX.search(asst, idx_warm + 10)
        warm_body = asst[idx_warm : m_end.start() if m_end else len(asst)]
        d_pos = warm_body.find("delay(")
        s_pos = warm_body.find("LocalTtsManager.synthesize(")
        if s_pos >= 0 and not (0 <= d_pos < s_pos):
            errs.append("Assistant.kt: warmFallbackPhrasesAsync()는 synthesize() 호출 전 delay() 대기가 필요함")
    return errs


def git_out(*args: str) -> str:
    return subprocess.check_output(["git", *args], text=True, errors="replace")


def diff_touches_sensitive_tts(diff_text: str) -> bool:
    for line in diff_text.splitlines():
        if line.startswith(("+++", "---", "@@", "diff ", "index ")):
            continue
        if line.startswith(("+", "-")) and SENSITIVE_RX.search(line[1:]):
            return True
    return False


def check_pre_commit() -> list[str]:
    errs = check_invariants()
    staged = {f.strip() for f in git_out("diff", "--cached", "--name-only").splitlines() if f.strip()}
    touched_prot = staged & PROTECTED_TTS_FILES
    touched_shared = staged & SHARED_TTS_FILES
    sensitive_shared = False
    if touched_shared:
        diff_txt = git_out("diff", "--cached", "-U0", "--", *sorted(touched_shared))
        sensitive_shared = diff_touches_sensitive_tts(diff_txt)
    mixed_feat = staged & UNRELATED_FEATURE_FILES
    if (touched_prot or sensitive_shared) and mixed_feat:
        errs.append(
            f"TTS 코드({sorted(touched_prot | touched_shared)})와 타 기능 파일({sorted(mixed_feat)})은 같은 커밋에 섞을 수 없습니다."
        )
    if (touched_prot or sensitive_shared) and os.environ.get("ALLOW_TTS_EDIT") != "1":
        errs.append(
            "보호된 TTS 영역 변경이 감지되었습니다. 의도된 TTS 작업이라면:\n"
            '  ALLOW_TTS_EDIT=1 git commit -m "fix(tts): 변경 내용"'
        )
    return errs


def check_ci_diff(base_sha: str, head_sha: str) -> list[str]:
    if not base_sha or set(base_sha) == {"0"}:
        print("INFO: CI diff skipped (no base sha)")
        return []
    check_ref = subprocess.run(["git", "cat-file", "-e", f"{base_sha}^{{commit}}"], capture_output=True)
    if check_ref.returncode != 0:
        print(f"INFO: CI diff skipped (base {base_sha[:7]} not in history)")
        return []
    commits = [c.strip() for c in git_out("rev-list", "--no-merges", f"{base_sha}..{head_sha}").splitlines() if c.strip()]
    errs = []
    for sha in commits:
        short = sha[:7]
        subj = git_out("log", "-1", "--format=%s", sha).strip()
        files = {f.strip() for f in git_out("diff-tree", "--no-commit-id", "--name-only", "-r", sha).splitlines() if f.strip()}
        touched_prot = files & PROTECTED_TTS_FILES
        touched_shared = files & SHARED_TTS_FILES
        sensitive_shared = False
        if touched_shared:
            diff_txt = git_out("show", "--format=", "-U0", sha, "--", *sorted(touched_shared))
            sensitive_shared = diff_touches_sensitive_tts(diff_txt)
        mixed_feat = files & UNRELATED_FEATURE_FILES
        if touched_prot:
            if not TTS_SCOPE_RX.match(subj):
                errs.append(f"커밋 {short} ({subj}): 보호 TTS 파일 수정 시 커밋 제목은 fix(tts): / test(tts): 등 단독 스코프여야 합니다.")
            if mixed_feat:
                errs.append(f"커밋 {short}: 보호 TTS 파일과 타 기능 파일({sorted(mixed_feat)})이 함께 수정됐습니다.")
        elif sensitive_shared and mixed_feat:
            errs.append(f"커밋 {short}: 공유 파일의 TTS 구간과 타 기능 파일({sorted(mixed_feat)})이 함께 수정됐습니다.")
    return errs


def main() -> int:
    args = sys.argv[1:]
    if not args or args[0] == "--invariants":
        errs = check_invariants()
    elif args[0] == "--pre-commit":
        errs = check_pre_commit()
    elif args[0] == "--ci-diff" and len(args) == 3:
        errs = check_ci_diff(args[1], args[2])
    else:
        print("Usage: check_tts_freeze.py [--invariants | --pre-commit | --ci-diff BASE HEAD]")
        return 2
    if errs:
        print("TTS_GUARD_FAILED:")
        for e in errs:
            print(" - " + e)
        return 1
    print("TTS_GUARD_OK")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
