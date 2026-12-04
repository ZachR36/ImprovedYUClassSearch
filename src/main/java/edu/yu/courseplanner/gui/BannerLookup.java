package edu.yu.courseplanner.gui;

import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Finds sections in any Banner term (including past "View Only" terms) by
 * course code or title, so a completed course can be added to a profile with
 * its real subject, number, credits and attribute codes.
 *
 * The whole term is paged in once (500 rows per request, about 4 requests per
 * term) and cached, so later searches in that term are instant.
 */
final class BannerLookup {
  private static final String BASE = "https://banner.oci.yu.edu/StudentRegistrationSsb/ssb";
  private static final int PAGE_SIZE = 500;
  /** Regular semesters only; Zman, DDS, Winter and pre-summer terms are skipped. */
  private static final Pattern REGULAR_TERM = Pattern.compile("(Fall|Spring|Summer) \\d{4}( \\(View Only\\))?");

  private static List<Map<String, Object>> terms;
  private static final Map<String, Map<String, Map<String, Object>>> sectionsByTerm = new HashMap<>();

  private BannerLookup() {
  }

  /** Regular terms Banner offers, newest first: [{code, description}]. */
  static synchronized List<Map<String, Object>> terms() throws IOException, InterruptedException {
    if (terms == null) {
      HttpClient client = newClient();
      Object parsed = Json.parse(get(client, BASE + "/classSearch/getTerms?searchTerm=&offset=1&max=100"));
      List<Map<String, Object>> out = new ArrayList<>();
      for (Object item : (List<?>) parsed) {
        Map<?, ?> term = (Map<?, ?>) item;
        String description = decode(String.valueOf(term.get("description"))).trim();
        if (REGULAR_TERM.matcher(description).matches()) {
          out.add(Map.of("code", String.valueOf(term.get("code")),
              "description", description.replace(" (View Only)", "")));
        }
      }
      terms = out;
    }
    return terms;
  }

  /**
   * Finds sections in a term matching what the student typed: a course code
   * ("COM2545", "COM 2545", or a prefix like "COM25"), or words from the title
   * ("operating systems"). Results are sorted by code then section.
   */
  static List<Map<String, Object>> search(String term, String query, int limit)
      throws IOException, InterruptedException {
    if (!term.matches("\\d{6}")) throw new IllegalArgumentException("Pick a term first.");
    String q = query.trim().toUpperCase();
    if (q.length() < 2) throw new IllegalArgumentException("Type a course code or part of the title.");
    String code = q.replaceAll("\\s+", "");
    String[] words = q.split("\\s+");
    List<Map<String, Object>> matches = new ArrayList<>();
    for (Map<String, Object> section : loadTerm(term).values()) {
      String sectionCode = (String) section.get("code");
      String title = ((String) section.get("title")).toUpperCase();
      boolean codeMatch = sectionCode.startsWith(code);
      boolean titleMatch = java.util.Arrays.stream(words).allMatch(title::contains);
      if (codeMatch || titleMatch) matches.add(section);
    }
    // Undergraduate courses (numbers below 5000) first, since that's what profiles track.
    matches.sort(java.util.Comparator.comparing((Map<String, Object> m) -> isGraduate((String) m.get("code")))
        .thenComparing(m -> (String) m.get("code"))
        .thenComparing(m -> (String) m.get("section")));
    return matches.size() > limit ? matches.subList(0, limit) : matches;
  }

  private static synchronized Map<String, Map<String, Object>> loadTerm(String term)
      throws IOException, InterruptedException {
    Map<String, Map<String, Object>> cached = sectionsByTerm.get(term);
    if (cached != null) return cached;
    // A fresh client per term: Banner keeps the selected term in the session cookie.
    HttpClient client = newClient();
    get(client, BASE + "/term/termSelection?mode=search");
    post(client, BASE + "/term/search?mode=search", "term=" + URLEncoder.encode(term, StandardCharsets.UTF_8));
    post(client, BASE + "/classSearch/resetDataForm", "");
    Map<String, Map<String, Object>> byCrn = new HashMap<>();
    int total = Integer.MAX_VALUE;
    for (int offset = 0; offset < total; offset += PAGE_SIZE) {
      Map<?, ?> page = (Map<?, ?>) Json.parse(get(client, BASE + "/searchResults/searchResults?txt_term=" + term
          + "&pageOffset=" + offset + "&pageMaxSize=" + PAGE_SIZE + "&sortColumn=subjectDescription&sortDirection=asc"));
      if (!Boolean.TRUE.equals(page.get("success"))) throw new IOException("Banner rejected the search for term " + term);
      total = ((Number) page.get("totalCount")).intValue();
      List<?> data = (List<?>) page.get("data");
      if (data == null || data.isEmpty()) break;
      for (Object row : data) {
        Map<String, Object> section = toSection(term, (Map<?, ?>) row);
        byCrn.put((String) section.get("crn"), section);
      }
    }
    sectionsByTerm.put(term, byCrn);
    return byCrn;
  }

  private static boolean isGraduate(String code) {
    String digits = code.replaceAll("\\D", "");
    return digits.length() >= 4 && Integer.parseInt(digits.substring(0, 1)) >= 5;
  }

  private static Map<String, Object> toSection(String term, Map<?, ?> row) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("term", term);
    out.put("termDescription", decode(String.valueOf(row.get("termDesc"))).replace(" (View Only)", ""));
    out.put("crn", String.valueOf(row.get("courseReferenceNumber")));
    String subject = String.valueOf(row.get("subject")).trim().toUpperCase();
    String number = String.valueOf(row.get("courseNumber")).trim().toUpperCase();
    out.put("department", subject);
    out.put("code", subject + number);
    out.put("section", String.valueOf(row.get("sequenceNumber")));
    out.put("title", decode(String.valueOf(row.get("courseTitle"))).trim());
    out.put("campus", String.valueOf(row.get("campusDescription")));
    Object credits = row.get("creditHours") != null ? row.get("creditHours") : row.get("creditHourLow");
    out.put("credits", credits instanceof Number n ? n.doubleValue() : null);
    List<String> codes = new ArrayList<>();
    List<String> descriptions = new ArrayList<>();
    if (row.get("sectionAttributes") instanceof List<?> attributes) {
      for (Object a : attributes) {
        Map<?, ?> attribute = (Map<?, ?>) a;
        codes.add(String.valueOf(attribute.get("code")).trim());
        descriptions.add(decode(String.valueOf(attribute.get("description"))).trim());
      }
    }
    out.put("attributes", codes);
    out.put("attributeDescriptions", descriptions);
    String instructor = "Staff";
    if (row.get("faculty") instanceof List<?> faculty && !faculty.isEmpty()) {
      instructor = String.valueOf(((Map<?, ?>) faculty.get(0)).get("displayName"));
    }
    out.put("instructor", instructor);
    return out;
  }

  private static HttpClient newClient() {
    return HttpClient.newBuilder()
        .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .connectTimeout(Duration.ofSeconds(20))
        .build();
  }

  private static String get(HttpClient client, String url) throws IOException, InterruptedException {
    return send(client, HttpRequest.newBuilder(URI.create(url)).GET());
  }

  private static String post(HttpClient client, String url, String form) throws IOException, InterruptedException {
    return send(client, HttpRequest.newBuilder(URI.create(url))
        .header("Content-Type", "application/x-www-form-urlencoded")
        .POST(HttpRequest.BodyPublishers.ofString(form)));
  }

  private static String send(HttpClient client, HttpRequest.Builder builder) throws IOException, InterruptedException {
    HttpResponse<String> response = client.send(builder.header("X-Requested-With", "XMLHttpRequest")
        .timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() != 200) throw new IOException("Banner returned HTTP " + response.statusCode());
    if (response.uri().getHost() == null || !response.uri().getHost().endsWith("yu.edu")) {
      throw new IOException("Banner redirected to " + response.uri().getHost() + "; it may be down for maintenance.");
    }
    return response.body();
  }

  private static String decode(String s) {
    return s.replace("&amp;", "&").replace("&#39;", "'").replace("&quot;", "\"")
        .replace("&lt;", "<").replace("&gt;", ">");
  }
}
