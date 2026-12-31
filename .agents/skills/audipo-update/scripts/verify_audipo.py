#!/usr/bin/env python3
"""
Audipo2 single-file HTML verifier.
Checks:
  1. No CR (\r) or NUL (\x00) bytes
  2. Exactly one <style>...</style> and one <script>...</script>
  3. Balanced CSS braces
  4. Main JS lexical/bracket/string/regex/template-literal syntax check
  5. All 5 inline Workers / AudioWorklets syntax check
  6. Zero duplicate HTML id="..." attributes
  7. Zero missing DOM IDs referenced via getElementById('...')
  8. Consistent app version across all 5 version locations
"""

import os
import re
import sys
from collections import Counter


def verify_js_syntax(js: str, label: str = "JS") -> int:
    i, n = 0, len(js)
    line_no = 1
    stack = []
    pairs = {')': '(', ']': '[', '}': '{'}
    prev_kind = 'punct'
    prev_word = ''
    REGEX_AFTER_WORDS = {
        'return', 'throw', 'case', 'delete', 'void', 'typeof',
        'yield', 'await', 'in', 'instanceof', 'of', 'new', 'else', 'do'
    }

    def can_start_regex():
        return prev_kind == 'punct' or (prev_kind == 'word' and prev_word in REGEX_AFTER_WORDS)

    template_brace_stack = []

    while i < n:
        c = js[i]
        nxt = js[i + 1] if i + 1 < n else ''
        if c == '\n':
            line_no += 1
            i += 1
            continue
        if c in ' \t\r':
            i += 1
            continue
        if c == '/' and nxt == '/':
            while i < n and js[i] != '\n':
                i += 1
            continue
        if c == '/' and nxt == '*':
            i += 2
            while i < n and not (js[i] == '*' and i + 1 < n and js[i + 1] == '/'):
                if js[i] == '\n':
                    line_no += 1
                i += 1
            i += 2
            continue
        if c == '/' and can_start_regex():
            reg_start_line = line_no
            i += 1
            in_class = False
            closed = False
            while i < n:
                rc = js[i]
                if rc == '\n':
                    raise SyntaxError(f"[{label}] Unterminated regex at line {reg_start_line}")
                if rc == '\\':
                    i += 2
                    continue
                if rc == '[':
                    in_class = True
                elif rc == ']' and in_class:
                    in_class = False
                elif rc == '/' and not in_class:
                    i += 1
                    while i < n and js[i].isalpha():
                        i += 1
                    closed = True
                    break
                i += 1
            if not closed:
                raise SyntaxError(f"[{label}] EOF in regex at line {reg_start_line}")
            prev_kind = 'close'
            prev_word = ''
            continue
        if c in ("'", '"'):
            q = c
            q_line = line_no
            i += 1
            closed = False
            while i < n:
                sc = js[i]
                if sc == '\n':
                    raise SyntaxError(f"[{label}] Unterminated string {q} at line {q_line}")
                if sc == '\\':
                    if i + 1 < n and js[i + 1] == '\n':
                        line_no += 1
                    i += 2
                    continue
                if sc == q:
                    i += 1
                    closed = True
                    break
                i += 1
            if not closed:
                raise SyntaxError(f"[{label}] EOF in string at line {q_line}")
            prev_kind = 'close'
            prev_word = ''
            continue
        if c == '`':
            i += 1
            while i < n:
                tc = js[i]
                if tc == '\n':
                    line_no += 1
                    i += 1
                    continue
                if tc == '\\':
                    if i + 1 < n and js[i + 1] == '\n':
                        line_no += 1
                    i += 2
                    continue
                if tc == '$' and i + 1 < n and js[i + 1] == '{':
                    stack.append(('{', line_no))
                    template_brace_stack.append(len(stack))
                    i += 2
                    prev_kind = 'punct'
                    prev_word = ''
                    break
                if tc == '`':
                    i += 1
                    prev_kind = 'close'
                    prev_word = ''
                    break
                i += 1
            continue
        if c.isalpha() or c in '_$':
            start = i
            while i < n and (js[i].isalnum() or js[i] in '_$'):
                i += 1
            prev_kind = 'word'
            prev_word = js[start:i]
            continue
        if c.isdigit():
            while i < n and (js[i].isalnum() or js[i] in '._'):
                i += 1
            prev_kind = 'close'
            prev_word = ''
            continue
        if c in '([{':
            stack.append((c, line_no))
            i += 1
            prev_kind = 'punct'
            prev_word = ''
            continue
        if c in ')]}':
            if not stack or stack[-1][0] != pairs[c]:
                raise SyntaxError(f"[{label}] Unmatched {c} at line {line_no}")
            stack.pop()
            i += 1
            if c == '}' and template_brace_stack and len(stack) == template_brace_stack[-1] - 1:
                template_brace_stack.pop()
                while i < n:
                    tc = js[i]
                    if tc == '\n':
                        line_no += 1
                        i += 1
                        continue
                    if tc == '\\':
                        if i + 1 < n and js[i + 1] == '\n':
                            line_no += 1
                        i += 2
                        continue
                    if tc == '$' and i + 1 < n and js[i + 1] == '{':
                        stack.append(('{', line_no))
                        template_brace_stack.append(len(stack))
                        i += 2
                        prev_kind = 'punct'
                        prev_word = ''
                        break
                    if tc == '`':
                        i += 1
                        prev_kind = 'close'
                        prev_word = ''
                        break
                    i += 1
                continue
            prev_kind = 'close'
            prev_word = ''
            continue
        if c in '+-' and nxt == c:
            i += 2
            prev_kind = 'close'
            prev_word = ''
            continue
        i += 1
        prev_kind = 'punct'
        prev_word = ''

    if stack:
        raise SyntaxError(f"[{label}] Unclosed brackets: {stack}")
    return line_no


def verify_css_braces(css: str) -> None:
    depth = 0
    in_comment = False
    i, n = 0, len(css)
    while i < n:
        if not in_comment and css[i:i + 2] == '/*':
            in_comment = True
            i += 2
            continue
        if in_comment and css[i:i + 2] == '*/':
            in_comment = False
            i += 2
            continue
        if not in_comment:
            if css[i] == '{':
                depth += 1
            elif css[i] == '}':
                depth -= 1
                if depth < 0:
                    raise SyntaxError(f"Unmatched CSS '}}' at index {i}")
        i += 1
    if depth != 0:
        raise SyntaxError(f"Unclosed CSS '{{' (depth={depth})")


def extract_array_worker(js: str, marker: str, label: str) -> int:
    start = js.index(marker)
    end = js.index("].join('\\n');", start)
    lines = re.findall(r"'([^']*)'", js[start:end])
    return verify_js_syntax('\n'.join(lines), label)


def extract_template_worker(js: str, marker: str, label: str) -> int:
    start = js.index(marker) + len(marker)
    end = js.index('`;', start)
    return verify_js_syntax(js[start:end], label)


def verify_file(path: str) -> None:
    if not os.path.isfile(path):
        raise FileNotFoundError(f"File not found: {path}")

    with open(path, 'r', encoding='utf-8') as f:
        html = f.read()

    if '\x00' in html:
        raise ValueError("NUL byte (\\x00) detected")
    if '\r' in html:
        raise ValueError("CR (\\r / CRLF) detected; use LF only")

    if html.count('<style>') != 1 or html.count('</style>') != 1:
        raise ValueError(f"Expected exactly 1 <style> block, got {html.count('<style>')}/{html.count('</style>')}")
    if html.count('<script>') != 1 or html.count('</script>') != 1:
        raise ValueError(f"Expected exactly 1 <script> block, got {html.count('<script>')}/{html.count('</script>')}")

    css = html[html.index('<style>') + 7:html.index('</style>')]
    verify_css_braces(css)

    js = html[html.index('<script>') + 8:html.index('</script>')]
    main_lines = verify_js_syntax(js, os.path.basename(path))

    w1 = extract_array_worker(js, 'const workerCode = [', 'OPFS_Worker')
    w2 = extract_array_worker(js, 'const wavWorkerCode = [', 'WAV_Scan_Worker')
    w3 = extract_array_worker(js, 'const VOCODER_WORKLET_CODE = [', 'Vocoder_AudioWorklet')
    w4 = extract_template_worker(js, 'const REC_DIRECT_WORKER_CODE = `', 'Rec_Direct_Worker')
    w5 = extract_template_worker(js, 'const REC_WORKLET_CODE = `', 'Rec_AudioWorklet')

    html_part = html[:html.index('<script>')]
    all_html_ids = re.findall(r'id="([^"]+)"', html_part)
    dup_html_ids = {k: v for k, v in Counter(all_html_ids).items() if v > 1}
    if dup_html_ids:
        raise ValueError(f"Duplicate HTML IDs: {dup_html_ids}")

    js_ids = set(re.findall(r"getElementById\('([^']+)'\)", js))
    missing_ids = js_ids - set(all_html_ids)
    if missing_ids:
        raise ValueError(f"Missing DOM IDs referenced in JS: {sorted(missing_ids)}")

    # Verify all 5 version locations match
    m_meta = re.search(r'<meta\s+name=["\']app-version["\']\s+content=["\']([^"\']+)["\']', html, re.I)
    m_set = re.search(r'id="settingsVersionLabel"[^>]*>現在:\s*(v\d+)<', html)
    m_wn = re.search(r'id="whatsNewSub"[^>]*>(v\d+)\s*に更新されました<', html)
    m_app = re.search(r"const\s+APP_VERSION\s*=\s*'(v\d+)'\s*;", js)
    m_rel = re.search(r"const\s+APP_RELEASE_NOTES\s*=\s*\[\s*\{\s*version:\s*'(v\d+)'\s*,\s*verNum:\s*(\d+)", js)

    versions = {
        'meta[app-version]': m_meta.group(1) if m_meta else None,
        'settingsVersionLabel': m_set.group(1) if m_set else None,
        'whatsNewSub': m_wn.group(1) if m_wn else None,
        'APP_VERSION': m_app.group(1) if m_app else None,
        'APP_RELEASE_NOTES[0]': m_rel.group(1) if m_rel else None,
    }
    unique_vers = set(versions.values())
    if None in unique_vers or len(unique_vers) != 1:
        raise ValueError(f"Version mismatch across 5 locations: {versions}")

    ver = next(iter(unique_vers))
    expected_num = int(ver[1:])
    if int(m_rel.group(2)) != expected_num:
        raise ValueError(f"APP_RELEASE_NOTES[0].verNum ({m_rel.group(2)}) != {expected_num}")

    size = os.path.getsize(path)
    print(
        f"VERIFIED {path} ({size:,} bytes). CSS braces OK. "
        f"Main JS OK ({main_lines} lines), OPFS Worker OK ({w1} lines), "
        f"WAV Worker OK ({w2} lines), Vocoder Worklet OK ({w3} lines), "
        f"Rec Direct Worker OK ({w4} lines), Rec Worklet OK ({w5} lines), "
        f"{len(js_ids)} DOM IDs, 0 duplicate HTML IDs, app-version={ver}."
    )


if __name__ == '__main__':
    target = sys.argv[1] if len(sys.argv) > 1 else 'index.html'
    try:
        verify_file(target)
    except Exception as exc:
        print(f"VERIFICATION FAILED: {exc}", file=sys.stderr)
        sys.exit(1)
