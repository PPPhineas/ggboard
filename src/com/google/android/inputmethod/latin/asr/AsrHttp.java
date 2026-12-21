package com.google.android.inputmethod.latin.asr;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Minimal dependency-free HTTP client for configurable ASR backends. */
public final class AsrHttp {
    private AsrHttp() {}

    public static final class HttpResult {
        public final int code;
        public final String body;
        HttpResult(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }

    public static String transcribe(AsrConfig c, byte[] wav) throws Exception {
        c.sanitize();
        String raw = c.url == null ? "" : c.url.trim();
        if (raw.isEmpty()) throw new IllegalArgumentException("服务地址为空");
        Map<String, String> headers = new LinkedHashMap<>();
        byte[] body;
        String endpoint;
        if (AsrConfig.PROTO_DEEPSEEK.equals(c.protocol)) {
            if (wav.length > 8 * 1024 * 1024) {
                throw new IllegalArgumentException("音频超过 DeepSeek ASR 的 8 MiB 限制");
            }
            endpoint = normalizeDeepSeekUrl(raw);
            String boundary = "----ggboardAsr" + Long.toHexString(System.nanoTime());
            body = buildDeepSeekMultipart(wav, boundary);
            headers.put("Content-Type", "multipart/form-data; boundary=" + boundary);
            headers.put("Accept", "application/json");
            if (!c.apiKey.isEmpty()) headers.put("Authorization", "Bearer " + c.apiKey);
        } else if (AsrConfig.PROTO_RAW.equals(c.protocol)) {
            endpoint = raw;
            body = wav;
            headers.put("Content-Type", "audio/wav");
            headers.put("Accept", "text/plain, application/json");
            if (!c.apiKey.isEmpty()) headers.put("Authorization", "Bearer " + c.apiKey);
        } else if (AsrConfig.PROTO_JSON_B64.equals(c.protocol)) {
            endpoint = raw;
            JSONObject o = new JSONObject();
            o.put("audio_base64", Base64.encodeToString(wav, Base64.NO_WRAP));
            o.put("format", "wav");
            if (!c.model.isEmpty()) o.put("model", c.model);
            if (!isAutoLanguage(c.language)) o.put("language", c.language.trim());
            if (!c.prompt.trim().isEmpty()) o.put("prompt", c.prompt.trim());
            body = o.toString().getBytes(StandardCharsets.UTF_8);
            headers.put("Content-Type", "application/json; charset=utf-8");
            headers.put("Accept", "application/json, text/plain");
            if (!c.apiKey.isEmpty()) headers.put("Authorization", "Bearer " + c.apiKey);
        } else {
            endpoint = normalizeOpenAiUrl(raw);
            String boundary = "----YGBoardAsr" + Long.toHexString(System.nanoTime());
            body = buildMultipart(c, wav, boundary);
            headers.put("Content-Type", "multipart/form-data; boundary=" + boundary);
            headers.put("Accept", "application/json");
            if (!c.apiKey.isEmpty()) headers.put("Authorization", "Bearer " + c.apiKey);
        }
        applyExtraHeaders(headers, c.extraHeaders);
        AsrPatch.dbg("http post url=" + endpoint + " body=" + body.length + " timeout=" + c.timeoutSec);
        HttpResult r = post(endpoint, body, headers, c.timeoutSec);
        if (r.code < 200 || r.code >= 300) {
            String hint = AsrConfig.PROTO_DEEPSEEK.equals(c.protocol) ? deepSeekErrorHint(r.code) : "";
            String detail = shorten(r.body, 260);
            String msg = "HTTP " + r.code + (hint.isEmpty() ? "" : "（" + hint + "）");
            throw new IOException(detail.isEmpty() ? msg : msg + ": " + detail);
        }
        String text = extractText(r.body);
        if (text == null) text = "";
        return text.trim();
    }

    private static boolean isAutoLanguage(String language) {
        if (language == null) return true;
        String s = language.trim().toLowerCase();
        return s.isEmpty() || s.equals("auto") || s.equals("自动");
    }

    private static String normalizeOpenAiUrl(String raw) throws Exception {
        String u = raw.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        if (u.endsWith("/audio/transcriptions")) return u;
        URL parsed = new URL(u);
        String path = parsed.getPath();
        if (path == null) path = "";
        if (path.endsWith("/v1") || path.endsWith("/v1/audio")) {
            return u + (path.endsWith("/v1") ? "/audio/transcriptions" : "/transcriptions");
        }
        if (path.isEmpty() || path.equals("/")) {
            return u + "/v1/audio/transcriptions";
        }
        return u;
    }

    private static String normalizeDeepSeekUrl(String raw) throws Exception {
        String u = raw.trim();
        if (u.isEmpty()) u = AsrConfig.DEFAULT_DEEPSEEK_URL;
        if (!u.contains("://")) u = "https://" + u;
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        URL parsed = new URL(u);
        String path = parsed.getPath();
        if (path == null) path = "";
        if (path.endsWith("/v1/tools/asr")) return u;
        if (path.endsWith("/v1")) return u + "/tools/asr";
        if (path.isEmpty() || path.equals("/")) return u + "/v1/tools/asr";
        return u;
    }

    private static String deepSeekErrorHint(int code) {
        switch (code) {
            case 400: return "音频需为 16 位 PCM WAV 或 Ogg Opus，且包含 file 字段";
            case 401: return "DeepSeek API Key 无效或未填写";
            case 403: return "无权访问 DeepSeek ASR";
            case 408: return "上传超时";
            case 413: return "音频文件超过 8 MiB";
            case 429: return "并发请求数超过账号上限";
            case 503: return "DeepSeek 服务繁忙，请稍后重试";
            case 504: return "DeepSeek 识别超时";
            default: return "";
        }
    }

    /**
     * DeepSeek ASR 只接受 multipart 中的 file 字段，语种自动识别，没有
     * model / language / prompt 参数。
     */
    private static byte[] buildDeepSeekMultipart(byte[] wav, String boundary) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(wav.length + 512);
        String h = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\n"
                + "Content-Type: audio/wav\r\n\r\n";
        out.write(h.getBytes(StandardCharsets.UTF_8));
        out.write(wav);
        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
        out.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    private static byte[] buildMultipart(AsrConfig c, byte[] wav, String boundary) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(wav.length + 4096);
        String model = c.model == null ? "" : c.model.trim();
        if (!model.isEmpty()) field(out, boundary, "model", model);
        if (!isAutoLanguage(c.language)) field(out, boundary, "language", c.language.trim());
        if (c.prompt != null && !c.prompt.trim().isEmpty()) field(out, boundary, "prompt", c.prompt.trim());
        field(out, boundary, "response_format", "json");
        field(out, boundary, "temperature", "0");
        String h = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\n"
                + "Content-Type: audio/wav\r\n\r\n";
        out.write(h.getBytes(StandardCharsets.UTF_8));
        out.write(wav);
        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
        out.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    private static void field(ByteArrayOutputStream out, String boundary, String name, String value) throws IOException {
        String h = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n";
        out.write(h.getBytes(StandardCharsets.UTF_8));
        out.write(value.getBytes(StandardCharsets.UTF_8));
        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
    }

    private static void applyExtraHeaders(Map<String, String> headers, String extra) {
        if (extra == null) return;
        String[] lines = extra.split("\\r?\\n");
        for (String line : lines) {
            int idx = line.indexOf(':');
            if (idx <= 0) continue;
            String name = line.substring(0, idx).trim();
            String value = line.substring(idx + 1).trim();
            if (name.isEmpty()) continue;
            String lower = name.toLowerCase();
            if (lower.equals("host") || lower.equals("content-length") || lower.equals("connection") || lower.equals("transfer-encoding")) {
                continue;
            }
            headers.put(name, value);
        }
    }

    private static HttpResult post(String url, byte[] body, Map<String, String> headers, int timeoutSec) throws IOException {
        URL early;
        try {
            early = new URL(url);
        } catch (Exception e) {
            throw new IllegalArgumentException("服务地址无效", e);
        }
        if ("https".equalsIgnoreCase(early.getProtocol())) {
            // Android 的 HttpsURLConnection 在部分双栈网络上会卡在不可达的 IPv6 地址上。
            // DeepSeek 的 api.deepseek.com 同时有 A/AAAA 记录，这里显式优先 IPv4 并走 TLS。
            return postHttpsIpv4(early, body, headers, timeoutSec);
        }
        HttpURLConnection conn = null;
        try {
            URL u = new URL(url);
            String scheme = u.getProtocol();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                throw new IllegalArgumentException("仅支持 http:// 或 https:// 地址");
            }
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(timeoutSec * 1000);
            conn.setReadTimeout(timeoutSec * 1000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setDoInput(true);
            conn.setUseCaches(false);
            conn.setInstanceFollowRedirects(true);
            for (Map.Entry<String, String> e : headers.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
            conn.setFixedLengthStreamingMode(body.length);
            AsrPatch.dbg("http open output stream");
            OutputStream os = conn.getOutputStream();
            try {
                os.write(body);
                os.flush();
            } finally {
                os.close();
            }
            AsrPatch.dbg("http request written, awaiting response");
            int code = conn.getResponseCode();
            AsrPatch.dbg("http response code=" + code);
            InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            String text = readAll(is);
            AsrPatch.dbg("http response read chars=" + text.length());
            return new HttpResult(code, text);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static HttpResult postHttpsIpv4(URL u, byte[] body, Map<String, String> headers, int timeoutSec) throws IOException {
        Socket raw = null;
        SSLSocket ssl = null;
        try {
            String host = u.getHost();
            int port = u.getPort() == -1 ? 443 : u.getPort();
            InetAddress[] addresses = InetAddress.getAllByName(host);
            InetAddress chosen = null;
            for (InetAddress a : addresses) {
                if (a instanceof Inet4Address) {
                    chosen = a;
                    break;
                }
            }
            if (chosen == null && addresses.length > 0) chosen = addresses[0];
            if (chosen == null) throw new IOException("无法解析主机: " + host);

            int timeoutMs = timeoutSec * 1000;
            raw = new Socket();
            raw.connect(new InetSocketAddress(chosen, port), timeoutMs);
            raw.setSoTimeout(timeoutMs);
            SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            ssl = (SSLSocket) factory.createSocket(raw, host, port, true);
            raw = null;
            SSLParameters params = ssl.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            ssl.setSSLParameters(params);
            ssl.startHandshake();

            String path = u.getFile();
            if (path == null || path.isEmpty()) path = "/";
            boolean defaultPort = u.getPort() == -1 || u.getPort() == 443;
            String hostHeader = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
            if (!defaultPort) hostHeader = hostHeader + ":" + u.getPort();
            StringBuilder req = new StringBuilder();
            req.append("POST ").append(path).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(hostHeader).append("\r\n");
            req.append("Connection: close\r\n");
            req.append("Accept-Encoding: identity\r\n");
            req.append("Content-Length: ").append(body.length).append("\r\n");
            for (Map.Entry<String, String> e : headers.entrySet()) {
                String name = e.getKey();
                if (name == null) continue;
                String lower = name.toLowerCase(Locale.US);
                if (lower.equals("host") || lower.equals("connection") || lower.equals("content-length")
                        || lower.equals("accept-encoding") || lower.equals("transfer-encoding")) {
                    continue;
                }
                req.append(name).append(": ").append(e.getValue()).append("\r\n");
            }
            req.append("\r\n");
            OutputStream os = ssl.getOutputStream();
            os.write(req.toString().getBytes(StandardCharsets.UTF_8));
            os.write(body);
            os.flush();
            AsrPatch.dbg("https ipv4=" + chosen.getHostAddress() + " request written");
            HttpResult result = readHttpResponse(new BufferedInputStream(ssl.getInputStream()));
            AsrPatch.dbg("https response code=" + result.code + " chars=" + result.body.length());
            return result;
        } finally {
            if (ssl != null) try { ssl.close(); } catch (Throwable ignored) {}
            if (raw != null) try { raw.close(); } catch (Throwable ignored) {}
        }
    }

    private static String readAsciiLine(InputStream in, int max) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') buf.write(b);
            if (buf.size() > max) throw new IOException("HTTP 响应行过长");
        }
        if (b == -1 && buf.size() == 0) return null;
        return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static void readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        while (len > 0) {
            int n = in.read(buf, off, len);
            if (n < 0) throw new IOException("HTTP 响应提前结束");
            off += n;
            len -= n;
        }
    }

    private static HttpResult readHttpResponse(InputStream in) throws IOException {
        ByteArrayOutputStream headBuf = new ByteArrayOutputStream();
        int state = 0;
        int b;
        while ((b = in.read()) != -1) {
            headBuf.write(b);
            if (state == 0 && b == '\r') state = 1;
            else if (state == 1 && b == '\n') state = 2;
            else if (state == 2 && b == '\r') state = 3;
            else if (state == 3 && b == '\n') break;
            else state = b == '\r' ? 1 : 0;
            if (headBuf.size() > 65536) throw new IOException("HTTP 响应头过长");
        }
        String head = new String(headBuf.toByteArray(), StandardCharsets.ISO_8859_1);
        String[] lines = head.split("\r\n");
        if (lines.length == 0) throw new IOException("HTTP 空响应");
        String[] statusParts = lines[0].split(" ");
        if (statusParts.length < 2) throw new IOException("HTTP 状态行无效");
        int code;
        try { code = Integer.parseInt(statusParts[1]); }
        catch (Throwable t) { throw new IOException("HTTP 状态码无效"); }
        String contentLength = null;
        String transferEncoding = null;
        String contentEncoding = null;
        for (int i = 1; i < lines.length; i++) {
            int idx = lines[i].indexOf(':');
            if (idx <= 0) continue;
            String k = lines[i].substring(0, idx).trim().toLowerCase(Locale.US);
            String v = lines[i].substring(idx + 1).trim();
            if (k.equals("content-length")) contentLength = v;
            else if (k.equals("transfer-encoding")) transferEncoding = v.toLowerCase(Locale.US);
            else if (k.equals("content-encoding")) contentEncoding = v.toLowerCase(Locale.US);
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        if (transferEncoding != null && transferEncoding.contains("chunked")) {
            while (true) {
                String sizeLine = readAsciiLine(in, 1024);
                if (sizeLine == null) throw new IOException("chunked 响应意外结束");
                int semi = sizeLine.indexOf(';');
                String sz = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
                int len;
                try { len = Integer.parseInt(sz, 16); }
                catch (Throwable t) { throw new IOException("chunk 大小无效"); }
                if (len == 0) {
                    while (true) {
                        String trailer = readAsciiLine(in, 4096);
                        if (trailer == null || trailer.isEmpty()) break;
                    }
                    break;
                }
                if (len < 0 || body.size() + len > 4_000_000) throw new IOException("HTTP 响应过大");
                byte[] chunk = new byte[len];
                readFully(in, chunk, 0, len);
                body.write(chunk);
                int cr = in.read();
                int lf = in.read();
                if (cr != '\r' || lf != '\n') throw new IOException("chunk 结尾无效");
            }
        } else if (contentLength != null) {
            int len;
            try { len = Integer.parseInt(contentLength); }
            catch (Throwable t) { len = -1; }
            if (len >= 0) {
                if (len > 4_000_000) throw new IOException("HTTP 响应过大");
                byte[] buf = new byte[len];
                readFully(in, buf, 0, len);
                body.write(buf);
            } else {
                readBodyUntilEof(in, body);
            }
        } else {
            readBodyUntilEof(in, body);
        }
        byte[] payload = body.toByteArray();
        if (contentEncoding != null && contentEncoding.contains("gzip")) {
            GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(payload));
            try { payload = readAllBytes(gz, 4_000_000); } finally { gz.close(); }
        }
        return new HttpResult(code, new String(payload, StandardCharsets.UTF_8));
    }

    private static void readBodyUntilEof(InputStream in, ByteArrayOutputStream out) throws IOException {
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
            if (out.size() > 4_000_000) throw new IOException("HTTP 响应过大");
        }
    }

    private static byte[] readAllBytes(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
            if (out.size() > limit) throw new IOException("HTTP 响应过大");
        }
        return out.toByteArray();
    }

    private static String readAll(InputStream is) throws IOException {
        if (is == null) return "";
        StringBuilder sb = new StringBuilder();
        BufferedReader r = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
        try {
            char[] buf = new char[4096];
            int n;
            while ((n = r.read(buf)) >= 0) {
                sb.append(buf, 0, n);
                if (sb.length() > 2_000_000) break;
            }
        } finally {
            r.close();
        }
        return sb.toString();
    }

    /** Accepts OpenAI, common self-hosted JSON shapes, or plain text. */
    public static String extractText(String body) {
        if (body == null) return null;
        String b = body.trim();
        if (b.isEmpty()) return "";
        char first = b.charAt(0);
        if (first != '{' && first != '[') {
            return b;
        }
        try {
            Object parsed = first == '{' ? new JSONObject(b) : new JSONArray(b);
            String s = findText(parsed, 0);
            if (s != null) return s;
            if (parsed instanceof JSONObject) {
                Object err = ((JSONObject) parsed).opt("error");
                if (err != null) return "";
            }
            return "";
        } catch (Throwable t) {
            return first == '{' || first == '[' ? "" : b;
        }
    }

    private static String findText(Object node, int depth) {
        if (node == null || depth > 7) return null;
        if (node instanceof String) return (String) node;
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            Iterator<String> it = o.keys();
            String[] preferred = {"text", "transcript", "result", "sentence", "content", "transcription"};
            for (String k : preferred) {
                if (!o.has(k)) continue;
                Object v = o.opt(k);
                if (v instanceof String) return (String) v;
            }
            String[] nested = {"data", "result", "output", "response", "results", "segments"};
            for (String k : nested) {
                if (!o.has(k)) continue;
                Object v = o.opt(k);
                if (v instanceof JSONObject || v instanceof JSONArray) {
                    String s = findText(v, depth + 1);
                    if (s != null) return s;
                }
            }
            JSONArray choices = o.optJSONArray("choices");
            if (choices != null && choices.length() > 0) {
                String s = findText(choices.opt(0), depth + 1);
                if (s != null) return s;
            }
            return null;
        }
        if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length() && i < 8; i++) {
                Object v = a.opt(i);
                if (v == null) continue;
                String s = findText(v, depth + 1);
                if (s != null) return s;
            }
        }
        return null;
    }

    public static byte[] buildWav(byte[] pcm16le, int sampleRate) {
        int dataLen = pcm16le.length;
        int total = dataLen + 36;
        byte[] out = new byte[dataLen + 44];
        ascii(out, 0, "RIFF");
        le32(out, 4, total);
        ascii(out, 8, "WAVE");
        ascii(out, 12, "fmt ");
        le32(out, 16, 16);
        le16(out, 20, 1);
        le16(out, 22, 1);
        le32(out, 24, sampleRate);
        le32(out, 28, sampleRate * 2);
        le16(out, 32, 2);
        le16(out, 34, 16);
        ascii(out, 36, "data");
        le32(out, 40, dataLen);
        System.arraycopy(pcm16le, 0, out, 44, dataLen);
        return out;
    }

    private static void ascii(byte[] b, int off, String s) {
        for (int i = 0; i < s.length(); i++) b[off + i] = (byte) s.charAt(i);
    }

    private static void le16(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xff);
        b[off + 1] = (byte) ((v >>> 8) & 0xff);
    }

    private static void le32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xff);
        b[off + 1] = (byte) ((v >>> 8) & 0xff);
        b[off + 2] = (byte) ((v >>> 16) & 0xff);
        b[off + 3] = (byte) ((v >>> 24) & 0xff);
    }

    public static String shorten(String s, int max) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').replace('\r', ' ').trim();
        if (t.length() <= max) return t;
        return t.substring(0, max) + "…";
    }
}
