package crawler;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;

public class comment_Parser {
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();

    private record CommentEntry(String name, String uid, String ip, String date, String memo) {}

    public static subResult geulp(String ID, String TYPE, ArrayList<String> targets, int concurrency) {

        CookieManager cookieManager = new CookieManager();
        cookieManager.setCookiePolicy(CookiePolicy.ACCEPT_ALL);

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .cookieHandler(cookieManager)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

        ConcurrentLinkedQueue<CommentEntry> allComments = new ConcurrentLinkedQueue<>();

        long startTime = System.currentTimeMillis();

        AtomicInteger completed = new AtomicInteger(0);
        AtomicInteger totalRetries = new AtomicInteger(0);
        AtomicInteger failedRequests = new AtomicInteger(0);

        int effectiveConcurrency = Math.max(1, concurrency);
        Semaphore semaphore = new Semaphore(effectiveConcurrency);
        ExecutorService taskExecutor = Executors.newFixedThreadPool(effectiveConcurrency);

        List<CompletableFuture<Void>> futures = new ArrayList<>();

        for (String target : targets) {
            int articleNo = Integer.parseInt(target);

            CompletableFuture<Void> future = CompletableFuture.runAsync(() -> {
                boolean acquired = false;

                try {
                    semaphore.acquire();
                    acquired = true;

                    sendWithRetry(client, ID, TYPE, articleNo, 3,
                            totalRetries)
                            .thenAccept(commentData -> {

                                        Set<String> excludeNames = new HashSet<>(
                                                Arrays.asList("댓글돌이", "추천제외1", "추천제외2")
                                        );

                                        for (Map<String, String> c : commentData) {

                                            String name = c.get("name");
                                            String uid = c.get("user_id");
                                            String type = c.get("nicktype");
                                            String ip = c.get("ip");
                                            String date = c.get("reg_date");
                                            String content = c.get("content");

                                            if (name == null) name = "";
                                            if (date == null) date = "";
                                            if (content == null) content = "";

                                            if (excludeNames.contains(name)) continue;

                                            String nt = switch (type) {
                                                case "20" -> "고정";
                                                case "00" -> "비고정";
                                                default -> "유동";
                                            };

                                            String displayName = nt + name;
                                            allComments.add(new CommentEntry(
                                                    displayName,
                                                    uid,
                                                    ip,
                                                    normalizeDate(date),
                                                    content
                                            ));
                                            CollectionProgress.recordComment(displayName, uid, ip);
                                        }

                                        synchronized (completed) {
                                            int done = completed.incrementAndGet();
                                            CollectionProgress.recordCommentRequest();
                                            if (done % 10 == 0 || done == targets.size()) {
                                                double pct = (double) done / targets.size() * 100;
                                                System.out.printf("진행: %d/%d (%.2f%%)%n",
                                                        done, targets.size(), pct);
                                            }
                                        }

                            }).join();

                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (CompletionException e) {
                    failedRequests.incrementAndGet();
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    System.out.println("\n글 번호: " + articleNo + " 처리 실패: " + cause.getMessage());
                } catch (Exception e) {
                    failedRequests.incrementAndGet();
                    System.out.println("\n글 번호: " + articleNo + " 처리 실패: " + e.getMessage());
                } finally {
                    CollectionProgress.recordFinishedCommentRequest();
                    if (acquired) {
                        semaphore.release();
                    }
                }

            }, taskExecutor);

            futures.add(future);
        }

        try {
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        } finally {
            taskExecutor.shutdownNow();
        }

        long totalElapsed = System.currentTimeMillis() - startTime;
        double finalRpSec = completed.get() / Math.max(0.001, totalElapsed / 1000.0);

        System.out.println("\n소요: " + (double) totalElapsed / 1000 + "초");
        System.out.println("모든 요청 완료, 총 집계: " + allComments.size());

        System.out.println("성공 요청 평균 속도 (일시정지 포함): " + finalRpSec + " r/s");
        System.out.println("총 재시도 횟수: " + totalRetries.get());
        System.out.println("총 실패 요청 수: " + failedRequests.get());

        ArrayList<String> resultNames = new ArrayList<>();
        ArrayList<String> resultIDs = new ArrayList<>();
        ArrayList<String> resultIps = new ArrayList<>();
        ArrayList<String> resultDays = new ArrayList<>();
        ArrayList<String> resultContents = new ArrayList<>();

        for (CommentEntry e : allComments) {
            resultNames.add(e.name());
            resultIDs.add(e.uid().isEmpty() ? null : e.uid());
            resultIps.add(e.ip().isEmpty() ? null : e.ip());
            resultDays.add(e.date());
            resultContents.add(e.memo());
        }

        CollectionProgress.publishNow();
        return new subResult(resultNames, resultIDs, resultIps, resultDays, resultContents);
    }

    private static CompletableFuture<List<Map<String, String>>> sendWithRetry(HttpClient client, String ID, String TYPE,
                                                           int articleNo, int maxRetry,
                                                           AtomicInteger totalRetries) {
        String galleryType = "mini".equals(TYPE) ? "MI" : "m".equals(TYPE) ? "M" : "G";
        String boardPath = "mini".equals(TYPE) ? "mini/" : "m".equals(TYPE) ? "mgallery/" : "";
        String encodedId = java.net.URLEncoder.encode(ID, StandardCharsets.UTF_8);
        String referer = "https://gall.dcinside.com/" + boardPath
                + "board/view/?id=" + encodedId + "&no=" + articleNo;
        String userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0 Safari/537.36";
        String payload = "id=" + encodedId + "&no=" + articleNo
                + "&cmt_id=" + encodedId + "&cmt_no=" + articleNo
                + "&focus_cno=&focus_pno=&e_s_n_o=0f317ce69463bdfaebe16f49"
                + "&comment_page=1&sort=D&prevCnt=&_GALLTYPE_=" + galleryType
                + "&secret_article_key=&clean=&nptest=";
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://gall.dcinside.com/board/comment/"))
                .version(HttpClient.Version.HTTP_1_1)
                .timeout(Duration.ofSeconds(15))
                .header("User-Agent", userAgent)
                .header("Accept", "application/json, text/javascript, */*; q=0.01")
                .header("Accept-Language", "ko-KR,ko;q=0.9,en-US;q=0.8,en;q=0.7")
                .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Origin", "https://gall.dcinside.com")
                .header("Referer", referer)
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();
        RunControl.awaitRequest();
        return client.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .thenApply(response -> {
                    if (response.statusCode() != 200) {
                        throw new IllegalStateException("댓글 HTTP " + response.statusCode());
                    }
                    return extractNamesWithInfo(response.body());
                })
                .exceptionallyCompose(ex -> {
                    if (maxRetry > 0) {
                        totalRetries.incrementAndGet();
                        // Avoid immediately repeating a rejected or throttled request.
                        return CompletableFuture.supplyAsync(() -> true,
                                        CompletableFuture.delayedExecutor(4L - maxRetry, TimeUnit.SECONDS))
                                .thenCompose(ignored -> sendWithRetry(client, ID, TYPE, articleNo,
                                        maxRetry - 1, totalRetries));
                    }
                    // The caller records the failure once and excludes it from successful requests.
                    return CompletableFuture.failedFuture(ex);
                });
    }
    private static List<Map<String, String>> extractNamesWithInfo(String json) {
        String body = json.strip();
        if (body.startsWith("\uFEFF")) body = body.substring(1).strip();
        if (body.isEmpty()) throw invalidResponse("빈 본문");
        if (body.startsWith("<")) throw invalidResponse("HTML 또는 XML 응답");

        JsonElement root;
        try {
            root = JSON.fromJson(body, JsonElement.class);
        } catch (JsonParseException ex) {
            throw invalidResponse("JSON 구문 오류");
        }
        if (!root.isJsonObject()) throw invalidResponse("JSON 객체가 아님");
        JsonObject envelope = root.getAsJsonObject();
        JsonElement comments = envelope.get("comments");
        if (comments == null || comments.isJsonNull()) {
            if ("0".equals(field(envelope, "total_cnt"))) return List.of();
            throw invalidResponse("댓글 목록 누락");
        }
        if (!comments.isJsonArray()) throw invalidResponse("댓글 목록이 배열이 아님");

        List<Map<String, String>> result = new ArrayList<>();
        for (JsonElement element : comments.getAsJsonArray()) {
            if (!element.isJsonObject()) throw invalidResponse("댓글 항목이 객체가 아님");
            JsonObject comment = element.getAsJsonObject();
            if (!comment.has("no")) continue;
            Map<String, String> data = new HashMap<>();
            for (String key : List.of("name", "user_id", "ip", "nicktype", "reg_date")) {
                data.put(key, field(comment, key));
            }
            data.put("content", normalizeContent(field(comment, "memo")));
            result.add(data);
        }
        return result;
    }

    private static IllegalStateException invalidResponse(String reason) {
        return new IllegalStateException("댓글 응답 형식 오류 (HTTP 200, " + reason + ")");
    }

    private static String field(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }

    private static String normalizeContent(String content) {
        if (content == null || content.isEmpty()) return "";

        content = content.replaceAll("<[^>]*>?|&nbsp;", "");
        content = content.replace("- dc App", "");
        content = content.replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&amp;", "&");
        return content.trim().replaceAll("\\s+", " ");
    }

    private static String normalizeDate(String date) {
        if (date == null || date.isEmpty()) return null;

        if (date.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}")) return date;

        try {
            if (date.matches("\\d{2}\\.\\d{2} \\d{2}:\\d{2}:\\d{2}")) {
                int currentYear = java.time.LocalDate.now().getYear();
                int currentMonth = java.time.LocalDate.now().getMonthValue();
                int month = Integer.parseInt(date.substring(0, 2));
                int year = (month > currentMonth) ? currentYear - 1 : currentYear;
                String normalized = year + "-" + date.replace(".", "-").replaceFirst("-", "-");
                return java.time.LocalDateTime.parse(
                        normalized.trim(),
                        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                ).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            }

            List<String> patterns = List.of(
                    "yyyy-MM-dd HH:mm:ss",
                    "yyyy.MM.dd HH:mm:ss",
                    "yyyy/MM/dd HH:mm:ss",
                    "yyyy-MM-dd HH:mm",
                    "yyyy.MM.dd HH:mm"
            );

            for (String pattern : patterns) {
                try {
                    return java.time.LocalDateTime.parse(
                            date.trim(),
                            java.time.format.DateTimeFormatter.ofPattern(pattern)
                    ).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                } catch (Exception ignored) {
                }
            }

        } catch (Exception e) {
            System.out.println("날짜 파싱 실패: " + date);
        }

        return null;
    }
}
