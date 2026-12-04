package edu.yu.courseplanner.gui;

import java.util.Collection;
import java.util.Map;

/** Minimal JSON serializer for the GUI's API responses (no external dependencies). */
final class Json {
  private Json() {
  }

  /** Parses JSON into Map (objects), List (arrays), String, Double, Boolean or null. */
  static Object parse(String text) {
    Parser parser = new Parser(text);
    Object value = parser.value();
    parser.skipWhitespace();
    if (parser.pos != text.length()) throw parser.error("trailing characters");
    return value;
  }

  private static final class Parser {
    private final String s;
    private int pos;

    Parser(String s) {
      this.s = s;
    }

    Object value() {
      skipWhitespace();
      if (pos >= s.length()) throw error("unexpected end");
      char c = s.charAt(pos);
      switch (c) {
        case '{' -> {
          pos++;
          Map<String, Object> map = new java.util.LinkedHashMap<>();
          skipWhitespace();
          if (peek('}')) return map;
          do {
            skipWhitespace();
            String key = string();
            skipWhitespace();
            expect(':');
            map.put(key, value());
            skipWhitespace();
          } while (consume(','));
          expect('}');
          return map;
        }
        case '[' -> {
          pos++;
          java.util.List<Object> list = new java.util.ArrayList<>();
          skipWhitespace();
          if (peek(']')) return list;
          do {
            list.add(value());
            skipWhitespace();
          } while (consume(','));
          expect(']');
          return list;
        }
        case '"' -> {
          return string();
        }
        default -> {
          if (s.startsWith("true", pos)) { pos += 4; return Boolean.TRUE; }
          if (s.startsWith("false", pos)) { pos += 5; return Boolean.FALSE; }
          if (s.startsWith("null", pos)) { pos += 4; return null; }
          int start = pos;
          while (pos < s.length() && "+-0123456789.eE".indexOf(s.charAt(pos)) >= 0) pos++;
          if (start == pos) throw error("unexpected '" + c + "'");
          return Double.parseDouble(s.substring(start, pos));
        }
      }
    }

    String string() {
      expect('"');
      StringBuilder out = new StringBuilder();
      while (true) {
        if (pos >= s.length()) throw error("unterminated string");
        char c = s.charAt(pos++);
        if (c == '"') return out.toString();
        if (c != '\\') {
          out.append(c);
          continue;
        }
        char e = s.charAt(pos++);
        switch (e) {
          case 'n' -> out.append('\n');
          case 't' -> out.append('\t');
          case 'r' -> out.append('\r');
          case 'b' -> out.append('\b');
          case 'f' -> out.append('\f');
          case 'u' -> {
            out.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
            pos += 4;
          }
          default -> out.append(e);
        }
      }
    }

    void skipWhitespace() {
      while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++;
    }

    boolean peek(char c) {
      if (pos < s.length() && s.charAt(pos) == c) {
        pos++;
        return true;
      }
      return false;
    }

    boolean consume(char c) {
      skipWhitespace();
      return peek(c);
    }

    void expect(char c) {
      skipWhitespace();
      if (!peek(c)) throw error("expected '" + c + "'");
    }

    IllegalArgumentException error(String message) {
      return new IllegalArgumentException("Bad JSON at " + pos + ": " + message);
    }
  }

  static String write(Object value) {
    StringBuilder out = new StringBuilder();
    append(out, value);
    return out.toString();
  }

  private static void append(StringBuilder out, Object value) {
    if (value == null) {
      out.append("null");
    } else if (value instanceof String s) {
      appendString(out, s);
    } else if (value instanceof Number n) {
      double d = n.doubleValue();
      if (Double.isFinite(d) && d == Math.rint(d) && Math.abs(d) < 1e15) {
        out.append((long) d);
      } else if (Double.isFinite(d)) {
        out.append(d);
      } else {
        out.append("null");
      }
    } else if (value instanceof Boolean b) {
      out.append(b);
    } else if (value instanceof Map<?, ?> map) {
      out.append('{');
      boolean first = true;
      for (Map.Entry<?, ?> entry : map.entrySet()) {
        if (!first) out.append(',');
        first = false;
        appendString(out, String.valueOf(entry.getKey()));
        out.append(':');
        append(out, entry.getValue());
      }
      out.append('}');
    } else if (value instanceof Collection<?> list) {
      out.append('[');
      boolean first = true;
      for (Object item : list) {
        if (!first) out.append(',');
        first = false;
        append(out, item);
      }
      out.append(']');
    } else if (value instanceof Object[] array) {
      append(out, java.util.Arrays.asList(array));
    } else {
      appendString(out, value.toString());
    }
  }

  private static void appendString(StringBuilder out, String s) {
    out.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        default -> {
          if (c < 0x20 || c == '<' || c == '>' || c == '&') {
            out.append(String.format("\\u%04x", (int) c));
          } else {
            out.append(c);
          }
        }
      }
    }
    out.append('"');
  }
}
