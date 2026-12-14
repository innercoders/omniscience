package opendota;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
    
public class Main {

    private static final int DEFAULT_QUEUE_SIZE = 100;
    private static final int DEFAULT_THREAD_IDLE_MS = 60000;
    private static final int DEFAULT_PROCESS_TIMEOUT_MS = 1800000;
    private static final Pattern CURL_HTTP_STATUS = Pattern.compile("returned error:?\\s*(\\d{3})");
    private static Semaphore parseLimiter;
    private static Semaphore blobLimiter;

    public static void main(String[] args) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(Integer.valueOf("5600")), 0);
        server.createContext("/", new MyHandler());
        server.createContext("/healthz", new HealthHandler());
        server.createContext("/blob", new BlobHandler());

        int cores = Runtime.getRuntime().availableProcessors();
        int maxThreads = parseEnvInt("PARSER_MAX_THREADS", Math.max(2, cores * 2));
        int maxConcurrent = parseEnvInt("PARSER_MAX_CONCURRENT", maxThreads);
        int maxBlobConcurrent = parseEnvInt("PARSER_MAX_BLOB_CONCURRENT", Math.max(1, maxThreads / 2));
        int queueSize = parseEnvInt("PARSER_QUEUE_SIZE", DEFAULT_QUEUE_SIZE);
        int idleMs = parseEnvInt("PARSER_THREAD_IDLE_MS", DEFAULT_THREAD_IDLE_MS);

        ThreadPoolExecutor executor = new ThreadPoolExecutor(
            maxThreads,
            maxThreads,
            idleMs,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(queueSize),
            new ThreadPoolExecutor.CallerRunsPolicy()
        );
        executor.allowCoreThreadTimeOut(true);
        parseLimiter = new Semaphore(Math.max(1, maxConcurrent));
        blobLimiter = new Semaphore(Math.max(1, Math.min(maxBlobConcurrent, maxThreads)));
        server.setExecutor(executor);
        server.start();

        // Re-register ourselves
        Timer timer = new Timer(); 
        TimerTask task = new RegisterTask(); 
        timer.schedule(task, 0, 5000);
    }
    
    static class MyHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange t) throws IOException {
            if (!tryAcquire(t, parseLimiter, 15)) return;
            try {
                t.sendResponseHeaders(200, 0);
                InputStream is = t.getRequestBody();
                OutputStream os = t.getResponseBody();
                try {
                    new Parse(is, os);
                }
                catch (Exception e)
                {
                    e.printStackTrace();
                }
                os.close();
            }
            finally {
                release(parseLimiter);
            }
        }
    }

    static class HealthHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange t) throws IOException {
            t.sendResponseHeaders(200, 2);
            OutputStream os = t.getResponseBody();
            os.write("ok".getBytes());
            os.close();
        }
    }

    static class BlobHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange t) throws IOException {
            if (!tryAcquire(t, blobLimiter, 30)) return;
            try {
                try {
                    Map<String, String> query = splitQuery(t.getRequestURI());
                    URL replayUrl = new URL(query.get("replay_url"));
                    int processTimeoutMs = parseEnvInt("PARSER_PROCESS_TIMEOUT_MS", DEFAULT_PROCESS_TIMEOUT_MS);
                    String cmd = String.format(
                        "set -euo pipefail; " +
                        "tmp=$(mktemp /tmp/replay.XXXXXX.dem); " +
                        "cleanup(){ rm -f \"$tmp\"; }; trap cleanup EXIT; " +
                        "curl --fail --location --connect-timeout 20 --max-time 600 " +
                        "--retry 5 --retry-all-errors --retry-delay 5 --retry-max-time 900 " +
                        "--speed-time 30 --speed-limit 1024 -o \"$tmp\" \"%s\"; " +
                        "magic=$(od -An -tx1 -N4 \"$tmp\" | tr -d '[:space:]'); " +
                        "if [ \"$magic\" = \"28b52ffd\" ]; then zstd -q -d -c \"$tmp\"; " +
                        "elif [ \"${magic#425a68}\" != \"$magic\" ]; then bunzip2 -c \"$tmp\"; " +
                        "else cat \"$tmp\"; fi | " +
                        "curl --fail -X POST -T - localhost:5600 | node processors/createParsedDataBlob.mjs",
                        replayUrl
                    );
                    System.err.println(cmd);
                    // Download, unzip, parse, aggregate
                    Process proc = new ProcessBuilder(new String[] {"bash", "-c", cmd})
                    .start();
                    ByteArrayOutputStream output = new ByteArrayOutputStream();
                    ByteArrayOutputStream error = new ByteArrayOutputStream();
                    StreamGobbler outGobbler = new StreamGobbler(proc.getInputStream(), output);
                    StreamGobbler errGobbler = new StreamGobbler(proc.getErrorStream(), error);
                    Thread outThread = new Thread(outGobbler);
                    Thread errThread = new Thread(errGobbler);
                    outThread.start();
                    errThread.start();

                    boolean finished = proc.waitFor(processTimeoutMs, TimeUnit.MILLISECONDS);
                    if (!finished) {
                        proc.destroyForcibly();
                        sendParserFailure(t, "replay_timeout", "download", true,
                            "Replay download/decompression pipeline timed out", null);
                        return;
                    }
                    int exitCode = proc.exitValue();
                    try {
                        outThread.join();
                        errThread.join();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }

                    String errorText = error.toString("UTF-8");
                    System.err.println(errorText);
                    if (exitCode != 0) {
                        BlobFailure failure = classifyBlobFailure(errorText, exitCode);
                        sendParserFailure(t, failure.code, failure.phase, failure.retryable,
                            failure.message, failure.upstreamStatus);
                    } else {
                        t.sendResponseHeaders(200, output.size());
                        output.writeTo(t.getResponseBody());
                        t.getResponseBody().close();
                    }
                }
                catch(InterruptedException e) {
                    Thread.currentThread().interrupt();
                    sendParserFailure(t, "parser_interrupted", "parser", true,
                        "Parser process was interrupted", null);
                }
            } finally {
                release(blobLimiter);
            }
        }
    }

    public static Map<String, String> splitQuery(URI uri) throws UnsupportedEncodingException {
        Map<String, String> query_pairs = new LinkedHashMap<String, String>();
        String query = uri.getQuery();
        String[] pairs = query.split("&");
        for (String pair : pairs) {
            int idx = pair.indexOf("=");
            query_pairs.put(URLDecoder.decode(pair.substring(0, idx), "UTF-8"), URLDecoder.decode(pair.substring(idx + 1), "UTF-8"));
        }
        return query_pairs;
    }

    // buffer size used for reading and writing
    private static final int BUFFER_SIZE = 8192;

    /**
     * Reads all bytes from an input stream and writes them to an output stream.
    */
    private static long copy(InputStream source, OutputStream sink) throws IOException {
        long nread = 0L;
        byte[] buf = new byte[BUFFER_SIZE];
        int n;
        while ((n = source.read(buf)) > 0) {
            sink.write(buf, 0, n);
            nread += n;
        }
        return nread;
    }

    private static int parseEnvInt(String name, int fallback) {
        try {
            String value = System.getenv(name);
            if (value == null || value.trim().isEmpty()) return fallback;
            return Integer.parseInt(value.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private static boolean tryAcquire(HttpExchange t, Semaphore limiter, int retryAfterSeconds) throws IOException {
        if (limiter == null) return true;
        if (!limiter.tryAcquire()) {
            byte[] body = "busy".getBytes();
            t.getResponseHeaders().add("Retry-After", String.valueOf(retryAfterSeconds));
            t.sendResponseHeaders(429, body.length);
            t.getResponseBody().write(body);
            t.getResponseBody().close();
            return false;
        }
        return true;
    }

    private static void release(Semaphore limiter) {
        if (limiter != null) {
            limiter.release();
        }
    }

    private static BlobFailure classifyBlobFailure(String errorText, int exitCode) {
        String error = errorText == null ? "" : errorText;
        String lower = error.toLowerCase();
        Integer upstreamStatus = extractCurlStatus(error);

        if (error.contains("curl: (28)") || lower.contains("operation timed out")) {
            return new BlobFailure("replay_timeout", "download", true,
                "Replay download timed out", upstreamStatus);
        }

        if (upstreamStatus != null) {
            if (upstreamStatus == 404) {
                return new BlobFailure("replay_404", "download", false,
                    "Replay URL returned 404", upstreamStatus);
            }
            if (upstreamStatus == 403) {
                return new BlobFailure("replay_403", "download", true,
                    "Replay URL returned 403", upstreamStatus);
            }
            if (upstreamStatus == 429) {
                return new BlobFailure("rate_limit", "download", true,
                    "Replay URL returned 429", upstreamStatus);
            }
            if (upstreamStatus >= 500) {
                return new BlobFailure(upstreamStatus == 502 ? "replay_502" : "replay_5xx", "download", true,
                    "Replay URL returned " + upstreamStatus, upstreamStatus);
            }
            return new BlobFailure("replay_http_error", "download", false,
                "Replay URL returned " + upstreamStatus, upstreamStatus);
        }

        if (lower.contains("data integrity error")
                || lower.contains("compressed file ends unexpectedly")
                || lower.contains("is not a bzip2 file")) {
            return new BlobFailure("invalid_replay", "decompression", false,
                "Replay file failed decompression", null);
        }

        return new BlobFailure("parser_internal_error", "parser", true,
            "Parser pipeline exited with code " + exitCode, null);
    }

    private static Integer extractCurlStatus(String errorText) {
        Matcher matcher = CURL_HTTP_STATUS.matcher(errorText);
        if (!matcher.find()) return null;
        try {
            return Integer.valueOf(matcher.group(1));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static void sendParserFailure(HttpExchange t, String code, String phase, boolean retryable,
            String message, Integer upstreamStatus) throws IOException {
        StringBuilder json = new StringBuilder();
        json.append("{\"code\":\"").append(jsonEscape(code)).append("\"");
        json.append(",\"phase\":\"").append(jsonEscape(phase)).append("\"");
        json.append(",\"retryable\":").append(retryable);
        json.append(",\"message\":\"").append(jsonEscape(message)).append("\"");
        if (upstreamStatus != null) {
            json.append(",\"upstreamStatus\":").append(upstreamStatus);
        }
        json.append("}");

        byte[] body = json.toString().getBytes(StandardCharsets.UTF_8);
        t.getResponseHeaders().set("Content-Type", "application/json");
        t.sendResponseHeaders(200, body.length);
        t.getResponseBody().write(body);
        t.getResponseBody().close();
    }

    private static String jsonEscape(String value) {
        if (value == null) return "";
        return value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t");
    }

    private static class BlobFailure {
        final String code;
        final String phase;
        final boolean retryable;
        final String message;
        final Integer upstreamStatus;

        BlobFailure(String code, String phase, boolean retryable, String message, Integer upstreamStatus) {
            this.code = code;
            this.phase = phase;
            this.retryable = retryable;
            this.message = message;
            this.upstreamStatus = upstreamStatus;
        }
    }

    private static class StreamGobbler implements Runnable {
        private final InputStream inputStream;
        private final OutputStream outputStream;

        StreamGobbler(InputStream inputStream, OutputStream outputStream) {
            this.inputStream = inputStream;
            this.outputStream = outputStream;
        }

        @Override
        public void run() {
            try {
                copy(inputStream, outputStream);
            } catch (IOException ignored) {
                // Best effort; output is optional.
            }
        }
    }
}

class RegisterTask extends TimerTask 
{ 
   public void run()
   {
        if (System.getenv().containsKey("SERVICE_REGISTRY_HOST")) {
            try {
                String ip = "";
                if (System.getenv().containsKey("EXTERNAL")) {
                    // If configured as external, request external IP and report it
                    ip = RegisterTask.shellExec("curl " + System.getenv().get("SERVICE_REGISTRY_HOST") + "/ip");
                } else {
                    // Otherwise, use hostname -i to get internal IP
                    ip = RegisterTask.shellExec("hostname -i");
                }
                int nproc = Runtime.getRuntime().availableProcessors();
                String postCmd = "curl -X POST --max-time 60 -L " + System.getenv().get("SERVICE_REGISTRY_HOST") + "/register/parser/" + ip + ":5600" + "?size=" + nproc + "&key=" + System.getenv().get("RETRIEVER_SECRET");
                System.err.println(postCmd);
                RegisterTask.shellExec(postCmd);
            } catch (Exception e) {
                System.err.println(e);
            }
        }
   }

   public static String shellExec(String cmdCommand) throws IOException {
        final StringBuilder stringBuilder = new StringBuilder();
        final Process process = Runtime.getRuntime().exec(cmdCommand);
        final BufferedReader bufferedReader = new BufferedReader(new InputStreamReader(process.getInputStream()));
        String line;
        while ((line = bufferedReader.readLine()) != null) {
            stringBuilder.append(line);
        }
        return stringBuilder.toString();
    }
} 
