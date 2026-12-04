package edu.yu.courseplanner.gui;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import edu.yu.courseplanner.catalog.CoreRequirementProgram;
import edu.yu.courseplanner.catalog.DegreeProgram;
import edu.yu.courseplanner.catalog.SearchEngine;
import edu.yu.courseplanner.model.CompletedCourse;
import edu.yu.courseplanner.model.Course;
import edu.yu.courseplanner.model.Recommendation;
import edu.yu.courseplanner.model.SchedulePlan;
import edu.yu.courseplanner.model.User;
import edu.yu.courseplanner.progress.CoreRequirementChecker;
import edu.yu.courseplanner.progress.DegreeProgressChecker;
import edu.yu.courseplanner.progress.HonorsProgressChecker;
import edu.yu.courseplanner.progress.RequirementStatus;
import edu.yu.courseplanner.recommendation.RecommendationEngine;
import edu.yu.courseplanner.recommendation.SchedulePlanner;
import edu.yu.courseplanner.session.UserSession;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Browser-based front end for the course planner. Starts a local-only HTTP
 * server that serves a single-page UI and a small JSON API backed by the same
 * search, progress, recommendation, and schedule code the CLI uses.
 *
 * Usage: java -cp target/classes edu.yu.courseplanner.gui.WebApp [port] [baseDir]
 */
public final class WebApp {
  private static Path baseDir = Path.of(".");
  private static String currentSemesterFile = "";
  private static String currentProfile = "";
  /** The planner keeps global static state, so every request is serialized. */
  private static final Object LOCK = new Object();

  private WebApp() {
  }

  public static void main(String[] args) throws IOException {
    int port = args.length >= 1 ? Integer.parseInt(args[0]) : 8080;
    if (args.length >= 2) baseDir = Path.of(args[1]);
    baseDir = baseDir.toAbsolutePath().normalize();

    DegreeProgram.setup(baseDir.resolve("MajorMinorRequirements.txt").toString());
    CoreRequirementProgram.setup(baseDir.resolve("CoreRequirements.txt").toString());
    List<String> semesters = listSemesterFiles();
    if (semesters.isEmpty()) throw new IOException("No *CoursesFinal.csv files found in " + baseDir);
    loadSemester(semesters.contains("spring2027CoursesFinal.csv") ? "spring2027CoursesFinal.csv" : semesters.get(0));
    UserSession.currentUser = new User();

    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
    server.createContext("/", WebApp::serveIndex);
    route(server, "/api/state", p -> state());
    route(server, "/api/semester", WebApp::switchSemester);
    route(server, "/api/search", WebApp::search);
    route(server, "/api/course", p -> courseDetails(requireCourse(p)));
    route(server, "/api/bookmark", WebApp::toggleBookmark);
    route(server, "/api/interested", WebApp::toggleInterested);
    route(server, "/api/progress", p -> progress());
    route(server, "/api/recommend", p -> recommend());
    route(server, "/api/schedule", WebApp::buildSchedules);
    route(server, "/api/schedule/save", WebApp::saveSchedule);
    route(server, "/api/profile/load", WebApp::loadProfile);
    route(server, "/api/profile/new", p -> newProfile());
    route(server, "/api/profile/save", WebApp::saveProfile);
    route(server, "/api/profile/update", WebApp::updateProfile);
    route(server, "/api/completed/add", WebApp::addCompleted);
    route(server, "/api/completed/remove", WebApp::removeCompleted);
    route(server, "/api/programs", WebApp::findPrograms);
    route(server, "/api/program/add", WebApp::addProgram);
    route(server, "/api/program/remove", WebApp::removeProgram);
    route(server, "/api/program/track", WebApp::setTrack);
    route(server, "/api/refresh", WebApp::startRefresh);
    route(server, "/api/israel", WebApp::setIsraelCredits);
    // Banner lookups can take seconds; they touch no planner state, so they skip the lock.
    route(server, "/api/terms", WebApp::bannerTerms, false);
    route(server, "/api/lookup", WebApp::bannerLookup, false);
    route(server, "/api/refresh/status", p -> CatalogRefresh.status());
    server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(4));
    server.start();
    System.out.println("YU Course Planner GUI running at http://localhost:" + port + "/");
  }

  // ------------------------------------------------------------ plumbing

  private static void route(HttpServer server, String path, Function<Map<String, String>, Object> handler) {
    route(server, path, handler, true);
  }

  private static void route(HttpServer server, String path, Function<Map<String, String>, Object> handler,
                            boolean locked) {
    server.createContext(path, exchange -> {
      if (!exchange.getRequestURI().getPath().equals(path)) {
        send(exchange, 404, "application/json", "{\"error\":\"Not found\"}");
        return;
      }
      try {
        Map<String, String> params = parseQuery(exchange.getRequestURI().getRawQuery());
        if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
          params.putAll(parseQuery(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
        }
        Object result;
        if (locked) {
          synchronized (LOCK) {
            result = handler.apply(params);
          }
        } else {
          result = handler.apply(params);
        }
        send(exchange, 200, "application/json", Json.write(result));
      } catch (ApiError e) {
        send(exchange, 400, "application/json", Json.write(Map.of("error", e.getMessage())));
      } catch (RuntimeException e) {
        e.printStackTrace();
        send(exchange, 500, "application/json", Json.write(Map.of("error", String.valueOf(e))));
      }
    });
  }

  private static void serveIndex(HttpExchange exchange) throws IOException {
    String path = exchange.getRequestURI().getPath();
    if (!path.equals("/") && !path.equals("/index.html")) {
      send(exchange, 404, "text/plain", "Not found");
      return;
    }
    try (InputStream in = WebApp.class.getResourceAsStream("/gui/index.html")) {
      if (in == null) {
        send(exchange, 500, "text/plain", "index.html missing from classpath (run mvn compile)");
        return;
      }
      send(exchange, 200, "text/html; charset=utf-8", new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  private static void send(HttpExchange exchange, int status, String type, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", type);
    exchange.getResponseHeaders().set("Cache-Control", "no-store");
    exchange.sendResponseHeaders(status, bytes.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(bytes);
    }
  }

  private static Map<String, String> parseQuery(String raw) {
    Map<String, String> params = new HashMap<>();
    if (raw == null || raw.isBlank()) return params;
    for (String pair : raw.split("&")) {
      int eq = pair.indexOf('=');
      String key = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
      String value = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
      params.put(key, value);
    }
    return params;
  }

  private static final class ApiError extends RuntimeException {
    ApiError(String message) {
      super(message);
    }
  }

  /** Runs planner code that reports through System.out and returns what it printed. */
  private static String captureOutput(Runnable action) {
    PrintStream original = System.out;
    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    System.setOut(new PrintStream(buffer, true, StandardCharsets.UTF_8));
    try {
      action.run();
    } finally {
      System.setOut(original);
    }
    return buffer.toString(StandardCharsets.UTF_8).trim();
  }

  private static String param(Map<String, String> p, String key) {
    String value = p.get(key);
    return value == null ? "" : value.trim();
  }

  private static Course requireCourse(Map<String, String> p) {
    try {
      Course course = SearchEngine.searchByCRN(Integer.parseInt(param(p, "crn")));
      if (course == null) throw new ApiError("CRN " + param(p, "crn") + " is not in this semester's data.");
      return course;
    } catch (NumberFormatException e) {
      throw new ApiError("CRN must be a number.");
    }
  }

  // ------------------------------------------------------------ semesters

  private static List<String> listSemesterFiles() {
    try (Stream<Path> files = Files.list(baseDir)) {
      return files.map(f -> f.getFileName().toString())
          .filter(name -> name.endsWith("CoursesFinal.csv"))
          .sorted()
          .toList();
    } catch (IOException e) {
      return List.of();
    }
  }

  private static void loadSemester(String fileName) {
    if (!listSemesterFiles().contains(fileName)) throw new ApiError("Unknown semester file: " + fileName);
    SearchEngine.mapByCRN.clear();
    SearchEngine.mapByCourseCode.clear();
    SearchEngine.mapByDep.clear();
    SearchEngine.mapByTeacher.clear();
    SearchEngine.mapByCredits.clear();
    SearchEngine.mapByName.clear();
    SearchEngine.mapByAttribute.clear();
    SearchEngine.mapByCampus.clear();
    try {
      SearchEngine.setup(baseDir.resolve(fileName).toString());
    } catch (IOException e) {
      throw new ApiError("Could not read " + fileName + ": " + e.getMessage());
    }
    // CRNs are semester-specific, so saved selections from another term are meaningless.
    UserSession.bookmarked.clear();
    UserSession.interested.clear();
    UserSession.currentSearchResults.clear();
    currentSemesterFile = fileName;
  }

  private static Object startRefresh(Map<String, String> p) {
    String file = param(p, "file").isEmpty() ? currentSemesterFile : param(p, "file");
    if (!listSemesterFiles().contains(file)) throw new ApiError("Unknown semester file: " + file);
    String problem = CatalogRefresh.start(baseDir, file, WebApp::onRefreshFinished);
    if (problem != null) throw new ApiError(problem);
    return CatalogRefresh.status();
  }

  /** Called from the refresh thread once the new CSV is in place. Reloads it if
   *  it is the semester on screen, keeping bookmarks/interested whose CRNs survive. */
  private static void onRefreshFinished(String file) {
    synchronized (LOCK) {
      if (!file.equals(currentSemesterFile)) return;
      List<Integer> bookmarks = new ArrayList<>(UserSession.bookmarked.keySet());
      List<Integer> interests = new ArrayList<>(UserSession.interested.keySet());
      loadSemester(file);
      for (int crn : bookmarks) {
        Course course = SearchEngine.searchByCRN(crn);
        if (course != null) UserSession.bookmarked.put(crn, course);
      }
      for (int crn : interests) {
        Course course = SearchEngine.searchByCRN(crn);
        if (course != null) UserSession.interested.put(crn, course);
      }
    }
  }

  private static Object switchSemester(Map<String, String> p) {
    loadSemester(param(p, "file"));
    return state();
  }

  private static String semesterLabel(String fileName) {
    String stem = fileName.replace("CoursesFinal.csv", "");
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("(.*?)(fall|spring|summer|winter)(\\d{4})").matcher(stem);
    if (!m.matches()) return stem;
    String season = Character.toUpperCase(m.group(2).charAt(0)) + m.group(2).substring(1);
    return season + " " + m.group(3) + (m.group(1).isEmpty() ? "" : " (" + m.group(1) + ")");
  }

  // ------------------------------------------------------------ state

  private static Map<String, Object> state() {
    Map<String, Object> out = new LinkedHashMap<>();
    List<Map<String, Object>> semesters = new ArrayList<>();
    for (String file : listSemesterFiles()) {
      semesters.add(Map.of("file", file, "label", semesterLabel(file),
          "refreshable", CatalogRefresh.isRefreshable(file)));
    }
    out.put("semesters", semesters);
    out.put("semester", currentSemesterFile);
    out.put("profiles", listProfiles());
    out.put("profile", currentProfile);
    out.put("user", userJson(UserSession.currentUser));
    List<Course> bookmarked = sortedCourses(UserSession.getBookmarked());
    out.put("bookmarked", bookmarked.stream().map(WebApp::courseJson).toList());
    out.put("bookmarkedCredits", bookmarked.stream().mapToDouble(Course::getCredits).sum());
    out.put("interested", sortedCourses(UserSession.getInterested()).stream().map(WebApp::courseJson).toList());
    out.put("warnings", UserSession.getCorequisiteWarnings());
    out.put("campuses", new java.util.TreeSet<>(SearchEngine.mapByCampus.keySet()));
    out.put("departments", new java.util.TreeSet<>(SearchEngine.mapByDep.keySet().stream().map(String::toUpperCase).toList()));
    return out;
  }

  private static List<Course> sortedCourses(List<Course> courses) {
    List<Course> sorted = new ArrayList<>(courses);
    sorted.sort((a, b) -> {
      int byCode = a.getCourseCode().compareTo(b.getCourseCode());
      return byCode != 0 ? byCode : a.getSection().compareTo(b.getSection());
    });
    return sorted;
  }

  private static Map<String, Object> userJson(User user) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("name", user.getName());
    out.put("honors", user.isHonors());
    out.put("campus", user.getCampus());
    out.put("school", user.getSchool());
    out.put("jewishStudiesTrack", user.getJewishStudiesTrack());
    out.put("mypEarlyDay", user.getMypEarlyDay());
    out.put("israelCredits", user.getCompletedCourseRecords().stream()
        .filter(c -> c.getCourseCode().equals(ISRAEL_CODE) && c.getCredits() != null)
        .mapToDouble(CompletedCourse::getCredits).sum());
    Map<String, DegreeProgram> catalog = DegreeProgram.getCatalog();
    List<Map<String, Object>> programs = new ArrayList<>();
    for (String key : user.getMajors()) programs.add(programJson(catalog, key, "major", user));
    for (String key : user.getMinors()) programs.add(programJson(catalog, key, "minor", user));
    out.put("programs", programs);
    List<Map<String, Object>> completed = new ArrayList<>();
    List<CompletedCourse> records = user.getCompletedCourseRecords();
    double credits = 0;
    for (int i = 0; i < records.size(); i++) {
      CompletedCourse c = records.get(i);
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("index", i);
      row.put("code", c.getCourseCode());
      row.put("credits", c.getCredits());
      row.put("department", c.getDepartment());
      row.put("attributes", new ArrayList<>(c.getAttributes()));
      completed.add(row);
      if (c.getCredits() != null) credits += c.getCredits();
    }
    out.put("completed", completed);
    out.put("completedCredits", credits);
    return out;
  }

  private static Map<String, Object> programJson(Map<String, DegreeProgram> catalog, String key, String kind, User user) {
    Map<String, Object> out = new LinkedHashMap<>();
    DegreeProgram program = catalog == null ? null : DegreeProgram.findByCatalogKey(catalog, key);
    out.put("key", key);
    out.put("kind", kind);
    out.put("label", program == null ? key + " (not found in catalog)" : program.getDisplayLabel());
    out.put("track", user.getSelectedProgramTrack(key));
    List<String> tracks = new ArrayList<>();
    if (program != null) {
      for (DegreeProgram.TrackChoiceRequirement choice : program.getTrackChoices()) {
        for (DegreeProgram.Track track : choice.getTracks()) tracks.add(track.getName());
      }
    }
    out.put("tracks", tracks);
    return out;
  }

  static Map<String, Object> courseJson(Course c) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("crn", c.getCRN());
    out.put("code", c.getCourseCode());
    out.put("department", c.getDepartment());
    out.put("number", c.getDeptNumber());
    out.put("section", c.getSection());
    out.put("name", c.getName());
    out.put("campus", c.getCampus());
    out.put("credits", c.getCredits());
    out.put("teacher", c.getTeacher());
    out.put("enrolled", c.getEnrolled());
    out.put("capacity", c.getMaxEnrolled());
    out.put("seats", c.getRemainingEnrollment());
    out.put("waitlist", c.getWaitlist());
    out.put("attributes", Arrays.stream(c.getAttributes()).filter(a -> !a.isBlank()).toList());
    out.put("meetings", meetingsJson(c));
    out.put("bookmarked", UserSession.bookmarked.containsKey(c.getCRN()));
    out.put("interested", UserSession.interested.containsKey(c.getCRN()));
    return out;
  }

  private static List<Map<String, Object>> meetingsJson(Course c) {
    List<Map<String, Object>> meetings = new ArrayList<>();
    for (String[][] m : c.getMeetings()) {
      if (m.length < 3 || m[1].length == 0 || m[2].length == 0
          || !m[1][0].matches("\\d{4}") || !m[2][0].matches("\\d{4}")) {
        continue;
      }
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("days", Arrays.stream(m[0]).map(String::trim).filter(d -> !d.isEmpty()).toList());
      row.put("start", m[1][0]);
      row.put("end", m[2][0]);
      row.put("building", m.length > 3 && m[3].length > 0 ? m[3][0] : "");
      row.put("room", m.length > 4 && m[4].length > 0 ? m[4][0] : "");
      meetings.add(row);
    }
    return meetings;
  }

  private static String formatGroups(String[][] groups) {
    List<String> parts = new ArrayList<>();
    for (String[] group : groups) {
      parts.add(group.length > 1 ? "(" + String.join(" OR ", group) + ")" : group[0]);
    }
    return String.join(" AND ", parts);
  }

  private static Map<String, Object> courseDetails(Course c) {
    Map<String, Object> out = courseJson(c);
    out.put("prerequisites", formatGroups(c.getPrerequisites()));
    out.put("corequisites", formatGroups(c.getCorequisites()));
    out.put("flexible", formatGroups(c.getFlexiblePrereqs()));
    out.put("notes", c.getManualRequirementNotes());
    out.put("description", c.getCourseDescription());
    out.put("attributeDescriptions", Arrays.stream(c.getAttributeDescriptions()).filter(a -> !a.isBlank()).toList());
    out.put("prereqsMet", c.prerequisitesSatisfied(UserSession.currentUser.getCompletedCourses()));
    List<Map<String, Object>> sections = new ArrayList<>();
    for (Course other : sortedCourses(SearchEngine.searchByCourseCode(c.getCourseCode()))) {
      if (other.getCRN() != c.getCRN()) sections.add(courseJson(other));
    }
    out.put("otherSections", sections);
    return out;
  }

  // ------------------------------------------------------------ search

  private static Object search(Map<String, String> p) {
    List<List<Course>> filters = new ArrayList<>();
    String crn = param(p, "crn");
    if (!crn.isEmpty()) {
      try {
        Course course = SearchEngine.searchByCRN(Integer.parseInt(crn));
        filters.add(course == null ? List.of() : List.of(course));
      } catch (NumberFormatException e) {
        throw new ApiError("CRN must be a number.");
      }
    }
    String code = param(p, "code").replaceAll("\\s+", "");
    if (!code.isEmpty()) {
      List<Course> matches = new ArrayList<>();
      for (Map.Entry<String, ArrayList<Course>> e : SearchEngine.mapByCourseCode.entrySet()) {
        if (e.getKey().startsWith(code.toUpperCase())) matches.addAll(e.getValue());
      }
      filters.add(matches);
    }
    if (!param(p, "name").isEmpty()) filters.add(SearchEngine.searchByName(param(p, "name").toLowerCase()));
    if (!param(p, "dept").isEmpty()) filters.add(SearchEngine.searchByDepartment(param(p, "dept").toLowerCase()));
    if (!param(p, "teacher").isEmpty()) filters.add(SearchEngine.searchByTeacher(param(p, "teacher").toLowerCase()));
    if (!param(p, "campus").isEmpty()) filters.add(SearchEngine.searchByCampus(param(p, "campus").toLowerCase()));
    if (!param(p, "attribute").isEmpty()) filters.add(SearchEngine.searchByAttributes(param(p, "attribute").toLowerCase()));
    if (!param(p, "credits").isEmpty()) {
      try {
        filters.add(SearchEngine.searchByCredits(Double.parseDouble(param(p, "credits"))));
      } catch (NumberFormatException e) {
        throw new ApiError("Credits must be a number.");
      }
    }
    List<Course> results;
    if (filters.isEmpty()) {
      results = new ArrayList<>(SearchEngine.mapByCRN.values());
    } else {
      Set<Course> current = new LinkedHashSet<>(filters.get(0));
      for (int i = 1; i < filters.size(); i++) current.retainAll(new HashSet<>(filters.get(i)));
      results = new ArrayList<>(current);
    }
    boolean openOnly = "true".equals(param(p, "open"));
    boolean eligibleOnly = "true".equals(param(p, "eligible"));
    boolean noConflict = "true".equals(param(p, "noConflict"));
    Set<String> excludedDepts = new HashSet<>();
    for (String d : param(p, "deptExclude").toLowerCase().split("\\s+")) if (!d.isBlank()) excludedDepts.add(d);
    results.removeIf(c -> excludedDepts.contains(c.getDepartment().toLowerCase()));
    Set<String> completed = UserSession.currentUser.getCompletedCourses();
    results.removeIf(c -> (openOnly && c.getRemainingEnrollment() <= 0)
        || (eligibleOnly && !c.prerequisitesSatisfied(completed))
        || (noConflict && conflictsWithBookmarks(c)));
    results = sortedCourses(results);
    UserSession.currentSearchResults = new ArrayList<>(results);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("total", results.size());
    out.put("results", results.stream().limit(500).map(WebApp::courseJson).toList());
    return out;
  }

  /** True if the course meets at the same time as any bookmarked section
   *  other than itself (bookmarked sections stay visible in results). */
  private static boolean conflictsWithBookmarks(Course course) {
    for (Course bookmarked : UserSession.bookmarked.values()) {
      if (bookmarked.getCRN() != course.getCRN() && UserSession.hasMeetingConflict(course, bookmarked)) {
        return true;
      }
    }
    return false;
  }

  // ------------------------------------------------------------ bookmarks

  private static Object toggleBookmark(Map<String, String> p) {
    Course course = requireCourse(p);
    boolean wasBookmarked = UserSession.bookmarked.containsKey(course.getCRN());
    boolean[] ok = new boolean[1];
    String message = captureOutput(() -> ok[0] = UserSession.bookmarkClass(String.valueOf(course.getCRN())));
    if (message.isEmpty()) {
      message = wasBookmarked ? "Removed " + course.getCourseCode() + " from bookmarks."
          : "Bookmarked " + course.getCourseCode() + " (CRN " + course.getCRN() + ").";
    }
    Map<String, Object> out = new LinkedHashMap<>(state());
    out.put("ok", ok[0]);
    out.put("message", message);
    return out;
  }

  private static Object toggleInterested(Map<String, String> p) {
    Course course = requireCourse(p);
    boolean was = UserSession.interested.containsKey(course.getCRN());
    captureOutput(() -> UserSession.interestedInClass(String.valueOf(course.getCRN())));
    Map<String, Object> out = new LinkedHashMap<>(state());
    out.put("ok", true);
    out.put("message", (was ? "Removed " : "Added ") + course.getCourseCode()
        + (was ? " from" : " to") + " your interested list.");
    return out;
  }

  // ------------------------------------------------------------ progress

  private static Map<String, Object> statusJson(String name, RequirementStatus status) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("name", name);
    out.put("satisfied", status.isSatisfied());
    out.put("remaining", status.getRemainingDescriptions());
    out.put("remainingCodes", status.getRemainingCourseCodes());
    out.put("notes", status.getManualNotes());
    out.put("allocationNotes", status.getAllocationNotes());
    return out;
  }

  /** Mirrors Runner.displayDegreeProgress: degree programs first, then core
   *  on the courses they did not use, then Honors independently. */
  private static Object progress() {
    User user = UserSession.currentUser;
    List<Object> sections = new ArrayList<>();
    List<String> problems = new ArrayList<>();
    Map<String, DegreeProgram> catalog = DegreeProgram.getCatalog();
    List<CompletedCourse> degreeUsed = new ArrayList<>();
    List<String> keys = new ArrayList<>(user.getMajors());
    keys.addAll(user.getMinors());
    for (String key : keys) {
      DegreeProgram program = catalog == null ? null : DegreeProgram.findByCatalogKey(catalog, key);
      if (program == null) {
        problems.add("Saved program key was not found in the catalog: " + key);
        continue;
      }
      DegreeProgressChecker.AllocationResult result = DegreeProgressChecker.allocate(program,
          user.getCompletedCourseRecords(), user.getSelectedProgramTrack(key));
      degreeUsed.addAll(result.usedCourses());
      Map<String, Object> section = statusJson(program.getDisplayLabel(), result.status());
      section.put("track", user.getSelectedProgramTrack(key));
      sections.add(section);
    }
    DegreeProgram primary = catalog == null ? null : DegreeProgram.findByCatalogKey(catalog, user.getMajor());
    if (primary != null) {
      CoreRequirementProgram core = CoreRequirementProgram.findForUser(user);
      if (core != null) {
        List<CompletedCourse> eligible = new ArrayList<>(user.getCompletedCourseRecords());
        eligible.removeAll(degreeUsed);
        sections.add(statusJson(core.getName(),
            CoreRequirementChecker.check(core, eligible, user.getJewishStudiesTrack())));
      } else {
        problems.add("No single core-requirement profile matches your school, campus, and primary major.");
      }
    }
    if (user.isHonors()) sections.add(statusJson("Honors Program", HonorsProgressChecker.check(user)));
    if (keys.isEmpty()) problems.add("No major or minor on this profile. Load a profile or add a program on the Profile tab.");
    return Map.of("sections", sections, "problems", problems);
  }

  // ------------------------------------------------------------ recommendations & schedules

  private static Object recommend() {
    List<Map<String, Object>> out = new ArrayList<>();
    List<Recommendation> recs = new ArrayList<>();
    captureOutput(() -> recs.addAll(RecommendationEngine.recommend(UserSession.currentUser)));
    for (Recommendation r : recs) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("course", courseJson(r.course()));
      row.put("reasons", r.reasons());
      row.put("cautions", r.cautions());
      row.put("offerings", r.offerings().stream().map(WebApp::courseJson).toList());
      out.add(row);
    }
    return Map.of("recommendations", out);
  }

  private static Object buildSchedules(Map<String, String> p) {
    boolean withoutBookmarks = "true".equals(param(p, "withoutBookmarks"));
    // The MYP early shiur day is part of the profile (set on the Profile tab).
    String earlyDay = "MYP".equalsIgnoreCase(UserSession.currentUser.getJewishStudiesTrack())
        ? UserSession.currentUser.getMypEarlyDay() : "";
    List<Course> original = UserSession.getBookmarked();
    List<SchedulePlan> plans = new ArrayList<>();
    String day = earlyDay;
    try {
      if (withoutBookmarks) UserSession.bookmarked.clear();
      captureOutput(() -> plans.addAll(SchedulePlanner.build(UserSession.currentUser, day)));
    } finally {
      if (withoutBookmarks) {
        UserSession.bookmarked.clear();
        for (Course c : original) UserSession.bookmarked.put(c.getCRN(), c);
      }
    }
    List<Map<String, Object>> out = new ArrayList<>();
    for (SchedulePlan plan : plans) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("credits", plan.credits());
      row.put("majorCourses", plan.majorCourses());
      row.put("minorCourses", plan.minorCourses());
      row.put("coreCourses", plan.coreCourses());
      List<Map<String, Object>> courses = new ArrayList<>();
      for (Course c : plan.courses()) {
        Map<String, Object> course = courseJson(c);
        course.put("reasons", plan.courseReasons().getOrDefault(c.getCRN(), List.of()));
        courses.add(course);
      }
      row.put("courses", courses);
      out.add(row);
    }
    return Map.of("plans", out);
  }

  private static Object saveSchedule(Map<String, String> p) {
    List<Course> courses = new ArrayList<>();
    for (String crn : param(p, "crns").split(",")) {
      if (crn.isBlank()) continue;
      Map<String, String> one = Map.of("crn", crn.trim());
      courses.add(requireCourse(one));
    }
    boolean replace = "true".equals(param(p, "replace"));
    boolean[] ok = new boolean[1];
    String message = captureOutput(() -> ok[0] = UserSession.bookmarkSchedule(courses, replace));
    Map<String, Object> out = new LinkedHashMap<>(state());
    out.put("ok", ok[0]);
    out.put("message", message.isEmpty() ? (ok[0] ? "Schedule saved." : "Schedule could not be saved.") : message);
    return out;
  }

  // ------------------------------------------------------------ profiles

  private static Path usersDir() {
    return baseDir.resolve("Users");
  }

  private static List<String> listProfiles() {
    try (Stream<Path> files = Files.list(usersDir())) {
      return files.map(f -> f.getFileName().toString())
          .filter(n -> n.endsWith(".txt"))
          .map(n -> n.substring(0, n.length() - 4))
          .sorted()
          .toList();
    } catch (IOException e) {
      return List.of();
    }
  }

  private static Path profilePath(String name) {
    if (!name.matches("[A-Za-z0-9_-]{1,64}")) {
      throw new ApiError("Profile names may only use letters, digits, '-' and '_'.");
    }
    return usersDir().resolve(name + ".txt");
  }

  private static Object loadProfile(Map<String, String> p) {
    String name = param(p, "name");
    Path path = profilePath(name);
    if (!Files.exists(path)) throw new ApiError("No saved profile named " + name);
    try {
      UserSession.currentUser = new User(path);
    } catch (IOException | IllegalArgumentException e) {
      throw new ApiError("Could not load profile: " + e.getMessage());
    }
    UserSession.bookmarked.clear();
    UserSession.interested.clear();
    currentProfile = name;
    Map<String, Object> out = new LinkedHashMap<>(state());
    out.put("message", "Loaded profile " + name + ".");
    return out;
  }

  private static Object newProfile() {
    UserSession.currentUser = new User();
    UserSession.bookmarked.clear();
    UserSession.interested.clear();
    currentProfile = "";
    Map<String, Object> out = new LinkedHashMap<>(state());
    out.put("message", "Started a new guest profile.");
    return out;
  }

  private static Object saveProfile(Map<String, String> p) {
    String name = param(p, "name").isEmpty() ? currentProfile : param(p, "name");
    Path path = profilePath(name);
    try {
      Files.createDirectories(usersDir());
      UserSession.currentUser.saveToFile(path);
    } catch (IOException e) {
      throw new ApiError("Could not save profile: " + e.getMessage());
    }
    currentProfile = name;
    Map<String, Object> out = new LinkedHashMap<>(state());
    out.put("message", "Saved profile to Users/" + name + ".txt");
    return out;
  }

  private static Object updateProfile(Map<String, String> p) {
    User user = UserSession.currentUser;
    if (p.containsKey("name") && !param(p, "name").isEmpty()) user.setName(param(p, "name"));
    if (p.containsKey("honors")) user.setHonors("true".equals(param(p, "honors")));
    if (p.containsKey("campus") && !param(p, "campus").isEmpty()) user.setCampus(param(p, "campus").toLowerCase());
    if (p.containsKey("school") && !param(p, "school").isEmpty()) user.setSchool(param(p, "school").toLowerCase());
    if (p.containsKey("jsTrack")) {
      user.setJewishStudiesTrack(param(p, "jsTrack").isEmpty() ? "undeclared" : param(p, "jsTrack"));
    }
    if (p.containsKey("earlyDay")) user.setMypEarlyDay(param(p, "earlyDay"));
    if (!"MYP".equalsIgnoreCase(user.getJewishStudiesTrack())) user.setMypEarlyDay("");
    Map<String, Object> out = new LinkedHashMap<>(state());
    out.put("message", "Profile updated (not yet saved to disk).");
    return out;
  }

  private static Object addCompleted(Map<String, String> p) {
    String code = param(p, "code").replaceAll("\\s+", "").toUpperCase();
    if (!code.matches("[A-Z]+\\d+[A-Z]?")) throw new ApiError("Course code should look like COM1320.");
    Double credits = null;
    if (!param(p, "credits").isEmpty()) {
      try {
        credits = Double.parseDouble(param(p, "credits"));
      } catch (NumberFormatException e) {
        throw new ApiError("Credits must be a number.");
      }
    }
    String dept = param(p, "department").isEmpty() ? code.replaceAll("\\d.*", "") : param(p, "department").toUpperCase();
    Set<String> attrs = new LinkedHashSet<>();
    for (String a : param(p, "attributes").toUpperCase().split("[,\\s]+")) if (!a.isBlank()) attrs.add(a);
    if (credits == null && attrs.isEmpty()) {
      // Default to this semester's catalog data when the student gives nothing extra.
      List<Course> offerings = SearchEngine.searchByCourseCode(code);
      if (!offerings.isEmpty()) {
        UserSession.currentUser.addCompletedClass(offerings.get(0));
        return withMessage("Added " + code + " using this semester's credits/attributes.");
      }
    }
    UserSession.currentUser.addCompletedCourse(new CompletedCourse(code, credits, dept, attrs));
    return withMessage("Added " + code + " to completed courses.");
  }

  private static Object removeCompleted(Map<String, String> p) {
    List<CompletedCourse> records = UserSession.currentUser.getCompletedCourseRecords();
    try {
      int index = Integer.parseInt(param(p, "index"));
      CompletedCourse c = records.get(index);
      UserSession.currentUser.removeCompletedCourse(c);
      return withMessage("Removed " + c.getCourseCode() + ".");
    } catch (NumberFormatException | IndexOutOfBoundsException e) {
      throw new ApiError("That completed course no longer exists; refresh the page.");
    }
  }

  private static Object findPrograms(Map<String, String> p) {
    Map<String, DegreeProgram> catalog = DegreeProgram.getCatalog();
    List<Map<String, Object>> out = new ArrayList<>();
    if (catalog != null) {
      List<DegreeProgram> matches = param(p, "q").isEmpty()
          ? new ArrayList<>(catalog.values()) : new ArrayList<>(DegreeProgram.findMatches(catalog, param(p, "q")));
      matches.sort((a, b) -> a.getDisplayLabel().compareToIgnoreCase(b.getDisplayLabel()));
      for (DegreeProgram program : matches) {
        out.add(Map.of("key", program.getCatalogKey(), "label", program.getDisplayLabel(),
            "minor", program.getDegreeType() != null && program.getDegreeType().equalsIgnoreCase("minor")));
      }
    }
    return Map.of("programs", out);
  }

  private static Object addProgram(Map<String, String> p) {
    Map<String, DegreeProgram> catalog = DegreeProgram.getCatalog();
    DegreeProgram program = catalog == null ? null : DegreeProgram.findByCatalogKey(catalog, param(p, "key"));
    if (program == null) throw new ApiError("Unknown program.");
    boolean minor = program.getDegreeType() != null && program.getDegreeType().equalsIgnoreCase("minor");
    if (minor) {
      UserSession.currentUser.addMinor(program.getCatalogKey());
    } else {
      UserSession.currentUser.addMajor(program.getCatalogKey());
    }
    return withMessage("Added " + program.getDisplayLabel() + ".");
  }

  private static Object removeProgram(Map<String, String> p) {
    String key = param(p, "key");
    UserSession.currentUser.removeMajor(key);
    UserSession.currentUser.removeMinor(key);
    UserSession.currentUser.removeSelectedProgramTrack(key);
    return withMessage("Removed program.");
  }

  private static Object setTrack(Map<String, String> p) {
    String key = param(p, "key");
    String track = param(p, "track");
    if (track.isEmpty()) {
      UserSession.currentUser.removeSelectedProgramTrack(key);
    } else {
      UserSession.currentUser.setSelectedProgramTrack(key, track);
    }
    return withMessage(track.isEmpty() ? "Cleared concentration." : "Concentration set to " + track + ".");
  }

  /** Israel-year credits are stored the way the CLI profiles already record
   *  them: HES1900 records of 16 credits per semester (32 for a full year). */
  static final String ISRAEL_CODE = "HES1900";

  private static Object setIsraelCredits(Map<String, String> p) {
    int credits;
    try {
      credits = Integer.parseInt(param(p, "credits"));
    } catch (NumberFormatException e) {
      throw new ApiError("Israel credits must be 0, 16 or 32.");
    }
    if (credits != 0 && credits != 16 && credits != 32) throw new ApiError("Israel credits must be 0, 16 or 32.");
    User user = UserSession.currentUser;
    for (CompletedCourse c : new ArrayList<>(user.getCompletedCourseRecords())) {
      if (c.getCourseCode().equals(ISRAEL_CODE)) user.removeCompletedCourse(c);
    }
    for (int i = 0; i < credits / 16; i++) {
      user.addCompletedCourse(new CompletedCourse(ISRAEL_CODE, 16.0, "HES", Set.of()));
    }
    return withMessage(credits == 0 ? "Removed Israel credits." : "Israel credits set to " + credits + ".");
  }

  private static Object bannerTerms(Map<String, String> p) {
    try {
      return Map.of("terms", BannerLookup.terms());
    } catch (IOException | InterruptedException | RuntimeException e) {
      throw new ApiError("Could not reach YU's registration system: " + e.getMessage());
    }
  }

  private static Object bannerLookup(Map<String, String> p) {
    Map<String, Object> section;
    try {
      section = BannerLookup.find(param(p, "term"), param(p, "crn"));
    } catch (IllegalArgumentException e) {
      throw new ApiError(e.getMessage());
    } catch (IOException | InterruptedException | RuntimeException e) {
      throw new ApiError("Could not reach YU's registration system: " + e.getMessage());
    }
    if (section == null) throw new ApiError("No section with CRN " + param(p, "crn") + " in that term.");
    return Map.of("section", section);
  }

  private static Object withMessage(String message) {
    Map<String, Object> out = new LinkedHashMap<>(state());
    out.put("message", message);
    return out;
  }
}
