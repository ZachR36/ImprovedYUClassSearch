package edu.yu.courseplanner.gui;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs the catalog refresh pipeline in the background for one semester CSV.
 * The steps mirror refresh-catalog.sh, but are launched from Java so the
 * button also works where bash is not available:
 *
 *   CatalogFetcher -> DescriptionFetcher -> PrereqExtractor -> RequirementMerger
 *
 * The Original/WithDescriptions CSVs are rewritten in place, as the script
 * does, and the Final CSV is replaced only after every step succeeds.
 */
final class CatalogRefresh {
  private static final String BASE = "https://banner.oci.yu.edu/StudentRegistrationSsb/ssb";
  /** Only plain "<season><year>CoursesFinal.csv" files map to a Banner term. */
  private static final Pattern FILE = Pattern.compile("(fall|spring|summer|winter)(\\d{4})CoursesFinal\\.csv");
  private static final int LOG_LINES = 200;

  private static boolean running;
  private static String file = "";
  private static String step = "";
  private static int stepNumber;
  private static String error;
  private static boolean succeeded;
  private static long startedAt;
  private static long finishedAt;
  private static final Deque<String> log = new ArrayDeque<>();

  private CatalogRefresh() {
  }

  static boolean isRefreshable(String fileName) {
    return FILE.matcher(fileName).matches();
  }

  /** Starts a refresh, or returns a reason it cannot start. */
  static synchronized String start(Path baseDir, String fileName, Consumer<String> onSuccess) {
    if (running) return "A refresh of " + file + " is already running.";
    Matcher m = FILE.matcher(fileName);
    if (!m.matches()) {
      return fileName + " is not named <season><year>CoursesFinal.csv, so its Banner term is unknown.";
    }
    if (!Files.isRegularFile(baseDir.resolve("HelperClasses/CatalogFetcher.java"))) {
      return "HelperClasses/CatalogFetcher.java was not found; start the GUI from the repository root.";
    }
    running = true;
    succeeded = false;
    error = null;
    file = fileName;
    step = "Starting";
    stepNumber = 0;
    startedAt = System.currentTimeMillis();
    finishedAt = 0;
    log.clear();
    String season = m.group(1);
    String year = m.group(2);
    Thread worker = new Thread(() -> run(baseDir, fileName, season, year, onSuccess), "catalog-refresh");
    worker.setDaemon(true);
    worker.start();
    return null;
  }

  static synchronized Map<String, Object> status() {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("running", running);
    out.put("file", file);
    out.put("step", step);
    out.put("stepNumber", stepNumber);
    out.put("steps", 5);
    out.put("succeeded", succeeded);
    out.put("error", error);
    out.put("startedAt", startedAt);
    out.put("finishedAt", finishedAt);
    out.put("elapsedSeconds", startedAt == 0 ? 0
        : ((finishedAt == 0 ? System.currentTimeMillis() : finishedAt) - startedAt) / 1000);
    out.put("log", new ArrayList<>(log));
    return out;
  }

  private static synchronized void setStep(int number, String name) {
    stepNumber = number;
    step = name;
    addLog("== " + name);
  }

  private static synchronized void addLog(String line) {
    log.addLast(line);
    while (log.size() > LOG_LINES) log.removeFirst();
  }

  private static synchronized void finish(String failure) {
    running = false;
    error = failure;
    succeeded = failure == null;
    step = succeeded ? "Done" : "Failed";
    finishedAt = System.currentTimeMillis();
  }

  private static void run(Path baseDir, String fileName, String season, String year, Consumer<String> onSuccess) {
    Path work = null;
    try {
      String name = season + year;
      setStep(1, "Looking up the Banner term for " + capitalize(season) + " " + year);
      String term = lookupTerm(capitalize(season) + " " + year);
      addLog("Term code " + term);

      String original = name + "CoursesOriginal.csv";
      String withDescriptions = name + "CoursesWithDescriptions.csv";
      Path finalCsv = baseDir.resolve(fileName);
      work = Files.createTempDirectory("catalog-refresh");
      Path extracted = work.resolve("extracted.csv");
      Path merged = work.resolve("merged.csv");

      setStep(2, "Downloading sections (CatalogFetcher)");
      runJava(baseDir, "HelperClasses/CatalogFetcher.java", original, term);
      setStep(3, "Fetching descriptions (DescriptionFetcher, the slow step)");
      runJava(baseDir, "HelperClasses/DescriptionFetcher.java", original, withDescriptions, term);
      setStep(4, "Extracting requirements (PrereqExtractor)");
      runJava(baseDir, "HelperClasses/PrereqExtractor.java", withDescriptions, extracted.toString());
      if (Files.exists(finalCsv)) {
        setStep(5, "Carrying over hand-corrected requirements (RequirementMerger)");
        runJava(baseDir, "HelperClasses/RequirementMerger.java",
            extracted.toString(), finalCsv.toString(), merged.toString());
        Files.copy(merged, finalCsv, StandardCopyOption.REPLACE_EXISTING);
      } else {
        setStep(5, "Writing " + fileName);
        Files.copy(extracted, finalCsv, StandardCopyOption.REPLACE_EXISTING);
      }
      addLog("Wrote " + fileName + ". Review flagged requirements with: java HelperClasses/PrereqAudit.java " + fileName);
      onSuccess.accept(fileName);
      finish(null);
    } catch (Exception e) {
      addLog("ERROR: " + e.getMessage());
      finish(e.getMessage() == null ? e.toString() : e.getMessage());
    } finally {
      if (work != null) deleteQuietly(work);
    }
  }

  /** Finds a term code such as 202701 from its Banner description ("Spring 2027"). */
  private static String lookupTerm(String description) throws IOException, InterruptedException {
    HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    HttpRequest request = HttpRequest.newBuilder(URI.create(BASE + "/classSearch/getTerms?searchTerm=&offset=1&max=60"))
        .header("X-Requested-With", "XMLHttpRequest")
        .timeout(Duration.ofSeconds(30))
        .GET().build();
    HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() != 200) throw new IOException("Banner returned HTTP " + response.statusCode() + " for the term list");
    Matcher m = Pattern.compile("\"code\"\\s*:\\s*\"(\\d+)\"\\s*,\\s*\"description\"\\s*:\\s*\"([^\"]*)\"").matcher(response.body());
    while (m.find()) {
      if (m.group(2).trim().equalsIgnoreCase(description)) return m.group(1);
    }
    throw new IOException("Banner has no term called \"" + description + "\" (yet).");
  }

  private static void runJava(Path baseDir, String script, String... args) throws IOException, InterruptedException {
    List<String> command = new ArrayList<>();
    command.add(ProcessHandle.current().info().command().orElse("java"));
    command.add(script);
    command.addAll(List.of(args));
    Process process = new ProcessBuilder(command).directory(baseDir.toFile()).redirectErrorStream(true).start();
    try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) addLog(line);
    }
    int exit = process.waitFor();
    if (exit != 0) throw new IOException(script + " exited with code " + exit + " (see log)");
  }

  private static String capitalize(String s) {
    return Character.toUpperCase(s.charAt(0)) + s.substring(1);
  }

  private static void deleteQuietly(Path dir) {
    try (var paths = Files.walk(dir)) {
      paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    } catch (IOException ignored) {
      // Temporary files only.
    }
  }
}
