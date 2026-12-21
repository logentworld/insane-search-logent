package com.sleepysoong.logent.insanesearch

import com.sleepysoong.logent.plugin.PluginHost
import com.sleepysoong.logent.plugin.WebRescue
import com.sleepysoong.logent.plugin.shellQuote
import java.security.MessageDigest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** 엔진 배포 위치와 실행 자산 이름. Termux 홈 기준 상대 경로예요. */
internal const val ENGINE_VERSION = "ead12c51633fa1e00ca8a048203da2439feb950e-logent-browser-use-2"
internal const val ENGINE_DIR = "plugins/insane-search"
internal const val ENGINE_ASSET_ENTRY = "assets/plugins/insane-search/engine.zip"
internal const val DEPLOY_TIMEOUT_SECONDS = 900
internal const val MAX_TOOL_TEXT = 26_000
internal const val MIN_MAX_CHARS = 1_000
internal const val MIN_TIMEOUT_SECONDS = 15
internal const val MAX_TIMEOUT_SECONDS = 900
internal const val LAYER = "insane-search"
internal const val UNVERIFIED_LAYER = "insane-search(미확인)"
internal const val DEPLOYED_MARKER = "INSANE_SEARCH_DEPLOYED"
internal const val READY_MARKER = "INSANE_SEARCH_READY"

/**
 * Termux에 내장한 insane-search 엔진의 배포와 호출을 맡아요.
 *
 * 콘텐츠 아카이브 자산은 argv 한도를 피하려고 `unzip -p`로 꺼내요.
 * 임시 디렉터리에 풀어 엔진 레이아웃과 Python 의존성을 검증한 뒤 원자 교체하고,
 * 마지막에만 VERSION을 기록해 실패한 배포가 성공으로 굳지 않게 해요.
 */
internal class EngineRuntime(private val engineVersion: String = ENGINE_VERSION) {
    private val mutex = Mutex()

    @Volatile
    private var host: PluginHost? = null

    @Volatile
    private var ready = false

    fun reset() {
        ready = false
    }

    suspend fun ensureReady(host: PluginHost): Result<Unit> {
        if (ready && this.host === host) return Result.success(Unit)
        return mutex.withLock {
            this.host = host
            if (ready) return@withLock Result.success(Unit)
            val archive = host.contentArchive("plugins/insane-search")
                .getOrElse { return@withLock Result.failure(it) }
            if (archive.isBlank()) {
                return@withLock Result.failure(IllegalStateException("콘텐츠 아카이브 경로가 비어 있어요."))
            }
            val identity = sha256Hex("$archive\u0000${host.appVersion}")
            val executed = host.shell(deployCommand(archive, identity), DEPLOY_TIMEOUT_SECONDS)
                .getOrElse { return@withLock Result.failure(it) }
            val output = executed.output
            if (!executed.success || (!output.contains(DEPLOYED_MARKER) && !output.contains(READY_MARKER))) {
                return@withLock Result.failure(IllegalStateException(failureReason(output)))
            }
            ready = true
            Result.success(Unit)
        }
    }

    suspend fun fetchPage(
        url: String,
        maxChars: Int,
        timeoutSeconds: Int,
    ): Result<WebRescue> {
        val target = url.trim()
        if (target.isEmpty()) return Result.failure(IllegalArgumentException("읽을 URL이 필요해요."))
        if (!target.startsWith("https://") && !target.startsWith("http://")) {
            return Result.failure(IllegalArgumentException("http(s) URL만 insane-search로 읽을 수 있어요."))
        }
        if (target.any { it == '\n' || it == '\r' || it == '\u0000' }) {
            return Result.failure(IllegalArgumentException("URL에 줄바꿈이나 NUL을 넣을 수 없어요."))
        }
        val activeHost = host
            ?: return Result.failure(IllegalStateException("insane-search 플러그인이 아직 준비되지 않았어요."))
        ensureReady(activeHost).onFailure { return Result.failure(it) }
        val limit = maxChars.coerceIn(MIN_MAX_CHARS, MAX_TOOL_TEXT)
        val timeout = timeoutSeconds.coerceIn(MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS)
        val executed = activeHost.shell(fetchCommand(target, limit), timeout)
            .getOrElse { return Result.failure(it) }
        return parse(executed.exitCode, executed.output)
    }

    private fun parse(exitCode: Int, output: String): Result<WebRescue> {
        if (exitCode == 78) {
            return Result.failure(
                IllegalStateException(output.trim().ifBlank { "insane-search를 실행할 수 없어요." }),
            )
        }
        val start = output.indexOf('{')
        val jsonText = if (start >= 0) {
            val end = output.lastIndexOf('}')
            if (end > start) {
                if (start == 0 && end == output.length - 1) output else output.substring(start, end + 1)
            } else {
                null
            }
        } else {
            null
        }
        val payload = jsonText
            ?.let { runCatching { JSON.parseToJsonElement(it) as? JsonObject }.getOrNull() }
            ?: return Result.failure(
                IllegalStateException("insane-search 결과를 해석하지 못했어요: ${output.takeLast(300)}"),
            )
        val ok = payload.boolean("ok") ?: false
        val text = payload.string("untrusted_text").orEmpty()
        val summary = payload.string("summary").orEmpty()
        val verdict = payload.string("verdict").orEmpty().ifBlank { summary }
        val verified = exitCode == 0 && ok && text.isNotBlank()
        val diagnostic = if (verified) {
            verdict
        } else {
            val stopReason = payload.string("stop_reason").orEmpty()
            buildString {
                if (verdict.isNotBlank()) append(verdict)
                if (stopReason.isNotBlank() && stopReason != verdict) {
                    if (isNotEmpty()) append(" · ")
                    append(stopReason)
                }
                if (summary.isNotBlank() && summary != verdict && summary != stopReason) {
                    if (isNotEmpty()) append(" · ")
                    append(summary)
                }
            }
        }
        val untriedArray = payload.array("untried_routes")
        val untriedRoutes = if (untriedArray.isNullOrEmpty()) {
            emptyList()
        } else {
            ArrayList<String>(untriedArray.size).apply {
                for (element in untriedArray) {
                    (element as? JsonPrimitive)?.contentOrNull?.let(::add)
                }
            }
        }
        return Result.success(
            WebRescue(
                text = if (verified) text else "",
                layer = if (verified) LAYER else UNVERIFIED_LAYER,
                status = null,
                verdict = diagnostic,
                untriedRoutes = untriedRoutes,
                needsBrowser = payload.boolean("needs_browser") == true,
            ),
        )
    }

    private fun failureReason(output: String): String {
        val tailLines = ArrayDeque<String>()
        var total = 0
        for (line in output.lineSequence()) {
            if (line.isBlank()) continue
            val kept = if (line.length > FAILURE_REASON_MAX_CHARS) {
                line.substring(line.length - FAILURE_REASON_MAX_CHARS)
            } else {
                line
            }
            if (tailLines.isNotEmpty()) total += 1
            tailLines.addLast(kept)
            total += kept.length
            while (tailLines.size > 1 && total - tailLines.first().length - 1 >= FAILURE_REASON_MAX_CHARS) {
                total -= tailLines.removeFirst().length + 1
            }
        }
        if (tailLines.isEmpty()) return "insane-search 배포에 실패했어요."
        val joined = buildString(total) {
            tailLines.forEachIndexed { index, line ->
                if (index > 0) append('\n')
                append(line)
            }
        }
        return if (joined.length > FAILURE_REASON_MAX_CHARS) {
            joined.substring(joined.length - FAILURE_REASON_MAX_CHARS)
        } else {
            joined
        }
    }

    private fun deployCommand(apkPath: String, identity: String): String {
        val quotedApk = shellQuote(apkPath)
        return buildString(DEPLOY_BASE_LENGTH + engineVersion.length * 2 + identity.length * 2 + quotedApk.length) {
            append(DEPLOY_PREFIX)
            append(engineVersion)
            append(DEPLOY_AFTER_VERSION)
            append(identity)
            append(DEPLOY_AFTER_CONTENT_CHECK)
            append(quotedApk)
            append('\n')
            append(DEPLOY_AFTER_APK)
            append(identity)
            append(DEPLOY_AFTER_STAGE_CONTENT)
            append(engineVersion)
            append(DEPLOY_SUFFIX)
        }
    }

    private fun fetchCommand(url: String, limit: Int): String {
        val quotedUrl = shellQuote(url)
        return buildString(FETCH_BASE_LENGTH + quotedUrl.length + 8) {
            append(FETCH_PREFIX)
            append(' ')
            append(quotedUrl)
            append(' ')
            append(FETCH_MIDDLE)
            append(limit)
            append(FETCH_SUFFIX)
        }
    }

    private fun JsonObject.string(name: String): String? =
        (this[name] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.boolean(name: String): Boolean? =
        (this[name] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.array(name: String): JsonArray? =
        this[name] as? JsonArray

    private companion object {
        const val HEX_CHARS = "0123456789abcdef"
        const val FAILURE_REASON_MAX_CHARS = 4_000

        val JSON = Json { ignoreUnknownKeys = true }

        // 정적 셸 템플릿은 클래스 적재 시 한 번만 trimMargin 처리해 호출마다 반복 파싱을 없애요.
        val DEPLOY_PREFIX = """
            |export PATH=/data/data/com.termux/files/usr/bin:${'$'}PATH
            |DIR="${'$'}HOME/.logent/plugins/insane-search"
            |mkdir -p "${'$'}DIR" || { echo "INSANE_SEARCH_DIR_FAILED"; exit 1; }
            |command -v python3 >/dev/null 2>&1 || { echo "INSANE_SEARCH_PYTHON_MISSING"; exit 78; }
            |python3 - <<'PY'
            |import importlib, importlib.metadata as metadata, re, sys
            |android = sys.platform == "android" or hasattr(sys, "getandroidapilevel")
            |_VERSION_NUMS = re.compile(r"\d+")
            |def version(name):
            |    return tuple(int(x) for x in _VERSION_NUMS.findall(metadata.version(name))[:3])
            |def check():
            |    if version("curl_cffi") < (0, 17, 0) or (android and version("cffi") < (2, 1, 1)):
            |        raise RuntimeError("라이브러리 버전을 갱신해야 해요.")
            |    for module in ("cffi", "_cffi_backend", "curl_cffi", "curl_cffi.requests", "bs4", "yaml", "pypdf", "markdownify", "yt_dlp"):
            |        importlib.import_module(module)
            |try:
            |    check()
            |except Exception:
            |    import os, shutil, subprocess, tempfile
            |    _SECRET_KEY = re.compile(r"key|token|secret|password|credential", re.I)
            |    _URL_RE = re.compile(r"https?://[^\s]+")
            |    _SECRET_KV = re.compile(r"(?i)((?:token|password|api[_-]?key|authorization)\s*[:=]\s*)[^\r\n]*")
            |    def diagnose(text):
            |        for key, value in os.environ.items():
            |            if value and _SECRET_KEY.search(key):
            |                text = text.replace(value, "[가렸어요]")
            |        text = _URL_RE.sub("[주소를 가렸어요]", text)
            |        text = _SECRET_KV.sub(r"\1[가렸어요]", text)
            |        print(text[-3000:], file=sys.stderr)
            |    def pip_install(packages, extra=()):
            |        with tempfile.TemporaryFile() as errors:
            |            result = subprocess.run(
            |                [sys.executable, "-m", "pip", "install", "--user", "--upgrade", "--disable-pip-version-check", *extra, *packages],
            |                stdout=errors, stderr=subprocess.STDOUT,
            |            )
            |            if result.returncode:
            |                errors.seek(0, os.SEEK_END)
            |                errors.seek(max(0, errors.tell() - 12000))
            |                diagnose(errors.read().decode("utf-8", "replace"))
            |                raise RuntimeError("필요한 Python 라이브러리를 설치하지 못했어요.")
            |    try:
            |        extra = ["--force-reinstall"]
            |        packages = ["curl_cffi>=0.17.0", "beautifulsoup4", "pyyaml", "pypdf", "markdownify", "yt-dlp"]
            |        if android:
            |            if not shutil.which("clang") or not shutil.which("pkg-config"):
            |                raise RuntimeError("Termux pkg로 clang과 pkg-config, libffi를 준비해야 해요.")
            |            ffi = subprocess.run(["pkg-config", "--cflags", "--libs", "libffi"], capture_output=True, text=True)
            |            if ffi.returncode:
            |                raise RuntimeError("Termux pkg의 libffi 개발 파일을 찾지 못했어요.")
            |            os.environ.setdefault("CC", "clang")
            |            prefix = os.environ.get("PREFIX", "/data/data/com.termux/files/usr")
            |            os.environ["CPPFLAGS"] = os.environ.get("CPPFLAGS", "") + " -I" + prefix + "/include"
            |            os.environ["LDFLAGS"] = os.environ.get("LDFLAGS", "") + " -L" + prefix + "/lib"
            |            pip_install(["setuptools", "wheel", "pycparser"])
            |            packages.insert(0, "cffi>=2.1.1")
            |            extra.extend(["--no-build-isolation", "--no-binary=cffi"])
            |        pip_install(packages, extra)
            |        # 이전 ABI의 확장 모듈을 재사용하지 않고 새 프로세스에서 검증해요.
            |        result = subprocess.run([sys.executable, "-c", "import cffi, _cffi_backend, curl_cffi, curl_cffi.requests, bs4, yaml, pypdf, markdownify, yt_dlp"], capture_output=True, text=True)
            |        if result.returncode:
            |            diagnose(result.stderr)
            |            raise RuntimeError("설치한 Python 라이브러리를 불러오지 못했어요.")
            |    except Exception as exc:
            |        print("INSANE_SEARCH_DEPS_FAILED: " + str(exc), file=sys.stderr)
            |        raise SystemExit(1)
            |PY
            |[ "${'$'}?" -eq 0 ] || exit 1
            |if [ "$(cat "${'$'}DIR/VERSION" 2>/dev/null)" = '
        """.trimMargin()

        const val DEPLOY_AFTER_VERSION = "' ] && [ \"\$(cat \"\$DIR/CONTENT\" 2>/dev/null)\" = '"

        val DEPLOY_AFTER_CONTENT_CHECK = """
            |' ] && [ -f "${'$'}DIR/engine/__main__.py" ]; then
            |  echo "$READY_MARKER"
            |  exit 0
            |fi
            |command -v unzip >/dev/null 2>&1 || { echo "INSANE_SEARCH_UNZIP_MISSING"; exit 78; }
            |APK=
        """.trimMargin()

        val DEPLOY_AFTER_APK = """
            |STAGE=${'$'}(mktemp -d "${'$'}DIR/stage.XXXXXXXX") || { echo "INSANE_SEARCH_STAGE_FAILED"; exit 1; }
            |trap 'rm -rf "${'$'}STAGE"' EXIT
            |unzip -p "${'$'}APK" '$ENGINE_ASSET_ENTRY' > "${'$'}STAGE/engine.zip" 2>/dev/null || { echo "INSANE_SEARCH_ASSET_FAILED"; exit 1; }
            |[ -s "${'$'}STAGE/engine.zip" ] || { echo "INSANE_SEARCH_ASSET_EMPTY"; exit 1; }
            |python3 - "${'$'}STAGE/engine.zip" "${'$'}STAGE/unpacked" <<'PY'
            |import pathlib, sys, zipfile
            |archive = pathlib.Path(sys.argv[1])
            |stage = pathlib.Path(sys.argv[2])
            |stage.mkdir(parents=True, exist_ok=True)
            |try:
            |    with zipfile.ZipFile(archive) as z:
            |        for info in z.infolist():
            |            parts = pathlib.PurePosixPath(info.filename).parts
            |            if info.filename.startswith("/") or ".." in parts:
            |                raise SystemExit("unsafe zip path")
            |        z.extractall(stage)
            |except Exception as exc:
            |    print(f"INSANE_SEARCH_EXTRACT_FAILED: ${'$'}{exc}", file=sys.stderr)
            |    raise SystemExit(1)
            |PY
            |[ "${'$'}?" -eq 0 ] || { echo "INSANE_SEARCH_EXTRACT_FAILED"; exit 1; }
            |[ -f "${'$'}STAGE/unpacked/engine/__main__.py" ] || { echo "INSANE_SEARCH_LAYOUT_FAILED"; exit 1; }
            |printf '%s' '
        """.trimMargin()

        val DEPLOY_AFTER_STAGE_CONTENT = """
            |' > "${'$'}STAGE/CONTENT" || exit 1
            |# 첫 교체 전에 이전 표식을 무효화하고 마지막에만 새 표식을 원자 교체해요.
            |rm -f "${'$'}DIR/CONTENT" || exit 1
            |rm -rf "${'$'}DIR/engine.old"
            |if [ -d "${'$'}DIR/engine" ]; then mv "${'$'}DIR/engine" "${'$'}DIR/engine.old" || { echo "INSANE_SEARCH_REPLACE_FAILED"; exit 1; }; fi
            |if ! mv "${'$'}STAGE/unpacked/engine" "${'$'}DIR/engine"; then
            |  [ -d "${'$'}DIR/engine.old" ] && mv "${'$'}DIR/engine.old" "${'$'}DIR/engine"
            |  echo "INSANE_SEARCH_REPLACE_FAILED"; exit 1
            |fi
            |rm -rf "${'$'}DIR/engine.old"
            |for file in SKILL.md LICENSE LOGENT-NOTICE.md DISCLAIMER.md UPSTREAM_COMMIT; do
            |  [ -f "${'$'}STAGE/unpacked/${'$'}file" ] && cp -f "${'$'}STAGE/unpacked/${'$'}file" "${'$'}DIR/${'$'}file"
            |done
            |test -f "${'$'}DIR/engine/__main__.py" || { echo "INSANE_SEARCH_ENGINE_MISSING"; exit 1; }
            |printf '%s' '
        """.trimMargin()

        val DEPLOY_SUFFIX = """
            |' > "${'$'}DIR/VERSION" || exit 1
            |mv -f "${'$'}STAGE/CONTENT" "${'$'}DIR/CONTENT" || exit 1
            |echo "$DEPLOYED_MARKER"
        """.trimMargin()

        val DEPLOY_BASE_LENGTH =
            DEPLOY_PREFIX.length +
                DEPLOY_AFTER_VERSION.length +
                DEPLOY_AFTER_CONTENT_CHECK.length +
                DEPLOY_AFTER_APK.length +
                DEPLOY_AFTER_STAGE_CONTENT.length +
                DEPLOY_SUFFIX.length +
                1

        val FETCH_PREFIX = """
            |export PATH=/data/data/com.termux/files/usr/bin:${'$'}PATH
            |DIR="${'$'}HOME/.logent/plugins/insane-search"
            |[ -f "${'$'}DIR/engine/__main__.py" ] || { echo "INSANE_SEARCH_NOT_DEPLOYED"; exit 78; }
            |command -v python3 >/dev/null 2>&1 || { echo "INSANE_SEARCH_PYTHON_MISSING"; exit 78; }
            |cd "${'$'}DIR" || { echo "INSANE_SEARCH_DIR_MISSING"; exit 78; }
            |export BRAVE_SEARCH_API_KEY=''
            |export INSANE_SEARCH_XAI=off
            |OUT=${'$'}(mktemp "${'$'}DIR/out.XXXXXX") || exit 1
            |ERR=${'$'}(mktemp "${'$'}DIR/err.XXXXXX") || exit 1
            |trap 'rm -f "${'$'}OUT" "${'$'}ERR"' EXIT
            |python3 -m engine
        """.trimMargin()

        val FETCH_MIDDLE = """
            |--json-content --no-playwright \
            |  --device auto --timeout 20 --max-attempts 24 >"${'$'}OUT" 2>"${'$'}ERR"
            |ENGINE_EXIT=${'$'}?
            |python3 - "${'$'}OUT" "${'$'}ERR" '
        """.trimMargin()

        val FETCH_SUFFIX = """
            |' "${'$'}ENGINE_EXIT" <<'PY'
            |import json, os, sys
            |out_path, err_path, limit, engine_exit = sys.argv[1], sys.argv[2], int(sys.argv[3]), int(sys.argv[4])
            |def read_tail(path, chars=800):
            |    with open(path, "rb") as f:
            |        f.seek(0, os.SEEK_END)
            |        f.seek(max(0, f.tell() - (chars * 4 + 4)))
            |        return f.read().decode("utf-8", "replace")[-chars:]
            |try:
            |    with open(out_path, encoding="utf-8") as f:
            |        data = json.load(f)
            |    if not isinstance(data, dict):
            |        raise TypeError("JSON 객체가 아니에요.")
            |except Exception as exc:
            |    print(json.dumps({"ok": False, "verdict": "error", "needs_browser": False, "untried_routes": [], "stop_reason": "엔진 결과를 읽지 못했어요.", "summary": f"엔진 출력을 해석하지 못했어요: {exc}", "stderr": read_tail(err_path)}, ensure_ascii=False, separators=(",", ":")))
            |    raise SystemExit(0)
            |keep = {k: data.get(k) for k in (
            |    "ok", "verdict", "final_url", "summary", "prompt_injection_risk",
            |    "untried_routes", "needs_browser", "stop_reason",
            |)}
            |text = (data.get("untrusted_text") or "")[:limit]
            |keep["untrusted_text"] = text
            |if engine_exit != 0 or not text.strip():
            |    keep["ok"] = False
            |if not keep.get("ok"):
            |    keep["stderr"] = read_tail(err_path)
            |print(json.dumps(keep, ensure_ascii=False, separators=(",", ":")))
            |PY
        """.trimMargin()

        val FETCH_BASE_LENGTH = FETCH_PREFIX.length + FETCH_MIDDLE.length + FETCH_SUFFIX.length + 2

        fun sha256Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            val chars = CharArray(digest.size * 2)
            for (i in digest.indices) {
                val value = digest[i].toInt() and 0xff
                chars[i * 2] = HEX_CHARS[value ushr 4]
                chars[i * 2 + 1] = HEX_CHARS[value and 0x0f]
            }
            return String(chars)
        }
    }
}
