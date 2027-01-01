/*
 * Copyright (C) 2012 Google Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.inject.servlet;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.base.Joiner;
import com.google.common.base.Splitter;
import com.google.common.net.UrlEscapers;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Some servlet utility methods.
 *
 * @author ntang@google.com (Michael Tang)
 */
final class ServletUtils {
  private static final Splitter SLASH_SPLITTER = Splitter.on('/');
  private static final Joiner SLASH_JOINER = Joiner.on('/');

  private ServletUtils() {
    // private to prevent instantiation.
  }

  /**
   * Gets the context path relative path of the URI. Returns the path of the resource relative to
   * the context path for a request's URI, or null if no path can be extracted.
   *
   * <p>Also performs url decoding and normalization of the path.
   */
  // @Nullable
  static String getContextRelativePath(
      // @Nullable
      final HttpServletRequest request) {
    if (request != null) {
      String contextPath = request.getContextPath();
      String requestURI = request.getRequestURI();
      if (contextPath.length() < requestURI.length()) {
        String suffix = requestURI.substring(contextPath.length());
        return normalizePath(suffix);
      } else if (requestURI.trim().length() > 0 && contextPath.length() == requestURI.length()) {
        return "/";
      }
    }
    return null;
  }

  /**
   * Normalizes a path by unescaping all safe, percent encoded characters, resolving dot-segments
   * and removing path parameters (e.g. {@code ;jsessionid=...}) from each path segment.
   */
  static String normalizePath(String path) {
    StringBuilder sb = new StringBuilder(path.length());
    int queryStart = path.indexOf('?');
    String query = null;
    if (queryStart != -1) {
      query = path.substring(queryStart);
      path = path.substring(0, queryStart);
    }
    // Normalize the path.  we need to decode path segments, normalize and rejoin in order to
    // 1. decode and normalize safe percent escaped characters.  e.g. %70 -> 'p'
    // 2. decode and interpret dangerous character sequences. e.g. /%2E/ -> '/./' -> '/'
    // 3. preserve dangerous encoded characters. e.g. '/%2F/' -> '///' -> '/%2F'
    // 4. strip path parameters. e.g. '/foo;a=b/bar' -> '/foo/bar'
    List<String> segments = new ArrayList<>();
    for (String segment : SLASH_SPLITTER.split(path)) {
      // This decodes all non-special characters from the path segment.  so if someone passes
      // /%2E/foo we will normalize it to /./foo and then /foo
      String decoded = lenientDecode(segment, UTF_8, false);
      // Strip path parameters (";param=value"). Per the Servlet spec (section 3.5) these are not
      // part of the path used for request mapping, and servlet containers remove them before
      // mapping. If we kept them, a filter bound to "/foo/*" would not match "/foo;a=b/bar", but
      // the container would still serve "/foo/bar", bypassing the filter. This is done after
      // decoding so that the encoded form ("%3B") is stripped as well, and before dot-segment
      // handling so that "..;a=b" is treated as "..", matching container behavior.
      int paramStart = decoded.indexOf(';');
      if (paramStart != -1) {
        decoded = decoded.substring(0, paramStart);
      }
      String normalized = UrlEscapers.urlPathSegmentEscaper().escape(decoded);
      if (".".equals(normalized)) {
        // skip
      } else if ("..".equals(normalized)) {
        // An empty segment (from a repeated '/') must not absorb the
        // "..": "/a//../b" has to resolve like "/a/../b", and a relative
        // "a/../b" must drop "a". Only the leading empty segment that
        // marks the root is kept.
        while (segments.size() > 1 && segments.get(segments.size() - 1).isEmpty()) {
          segments.remove(segments.size() - 1);
        }
        if (segments.size() > 1 || (segments.size() == 1 && !segments.get(0).isEmpty())) {
          segments.remove(segments.size() - 1);
        }
      } else {
        segments.add(normalized);
      }
    }
    SLASH_JOINER.appendTo(sb, segments);
    if (query != null) {
      sb.append(query);
    }
    return sb.toString();
  }

  /**
   * Removes {@code "."} and {@code ".."} segments from an already percent-decoded path, and
   * collapses repeated {@code '/'} separators. {@code ".."} segments that would climb above the
   * start of the path are dropped.
   *
   * <p>Percent-decoding a path can turn encoded separators into real ones (e.g. {@code "..%2F"}
   * becomes {@code "../"}), producing traversal sequences that were not resolved when the request
   * was routed by {@link #normalizePath}, which deliberately preserves {@code %2F}. This must be
   * applied to any decoded path that is handed to user code.
   */
  static String removeDotSegments(String path) {
    if (path == null || path.isEmpty()) {
      return path;
    }
    List<String> segments = new ArrayList<>();
    // Whether the result should end with '/', e.g. for "/foo/", "/foo/." or "/foo/bar/..". A
    // trailing "." or ".." names a directory, so (as in RFC 3986 section 5.2.4) the result keeps a
    // trailing '/': "/foo/." -> "/foo/" and "/foo/bar/.." -> "/foo/".
    boolean trailingSlash = false;
    for (String segment : SLASH_SPLITTER.split(path)) {
      if (segment.isEmpty() || ".".equals(segment)) {
        trailingSlash = true;
      } else if ("..".equals(segment)) {
        // A ".." with nothing left to remove is dropped rather than rejected, as in RFC 3986
        // section 5.2.4 and normalizePath(). The request has already been routed at this point, and
        // throwing from getPathInfo() would surface as an unexpected error in servlet code.
        if (!segments.isEmpty()) {
          segments.remove(segments.size() - 1);
        }
        trailingSlash = true;
      } else {
        segments.add(segment);
        trailingSlash = false;
      }
    }
    StringBuilder sb = new StringBuilder(path.length());
    if (path.charAt(0) == '/') {
      sb.append('/');
    }
    SLASH_JOINER.appendTo(sb, segments);
    if (trailingSlash && !segments.isEmpty()) {
      sb.append('/');
    }
    return sb.toString();
  }


  /**
   * Percent-decodes a US-ASCII string into a Unicode string. The specified encoding is used to
   * determine what characters are represented by any consecutive sequences of the form
   * "%<i>XX</i>". This is the lenient kind of decoding that will simply ignore and copy as-is any
   * "%XX" sequence that is invalid (for example, "%HH").
   *
   * @param string a percent-encoded US-ASCII string
   * @param encoding a character encoding
   * @param decodePlus boolean to indicate whether to decode '+' as ' '
   * @return a Unicode string
   */
  private static String lenientDecode(String string, Charset encoding, boolean decodePlus) {

    checkNotNull(string);
    checkNotNull(encoding);

    if (decodePlus) {
      string = string.replace('+', ' ');
    }

    int firstPercentPos = string.indexOf('%');

    if (firstPercentPos < 0) {
      return string;
    }

    ByteAccumulator accumulator = new ByteAccumulator(string.length(), encoding);
    StringBuilder builder = new StringBuilder(string.length());

    if (firstPercentPos > 0) {
      builder.append(string, 0, firstPercentPos);
    }

    for (int srcPos = firstPercentPos; srcPos < string.length(); srcPos++) {

      char c = string.charAt(srcPos);

      if (c < 0x80) { // ASCII
        boolean processed = false;

        if (c == '%'
            && string.length() >= srcPos + 3
            && string.charAt(srcPos + 1) != '+'
            && string.charAt(srcPos + 1) != '-') {
          String hex = string.substring(srcPos + 1, srcPos + 3);

          try {
            int encoded = Integer.parseInt(hex, 16);

            if (encoded >= 0) {
              accumulator.append((byte) encoded);
              srcPos += 2;
              processed = true;
            }
          } catch (NumberFormatException ignore) {
            // Expected case (badly formatted % group)
          }
        }

        if (!processed) {
          if (accumulator.isEmpty()) {
            // We're not accumulating elements of a multibyte encoded
            // char, so just toss it right into the result string.

            builder.append(c);
          } else {
            accumulator.append((byte) c);
          }
        }
      } else { // Non-ASCII
        // A non-ASCII char marks the end of a multi-char encoding sequence,
        // if one is in progress.

        accumulator.dumpTo(builder);
        builder.append(c);
      }
    }

    accumulator.dumpTo(builder);

    return builder.toString();
  }

  /** Accumulates byte sequences while decoding strings, and encodes them into a StringBuilder. */
  private static class ByteAccumulator {
    private byte[] bytes;
    private int length;
    private final Charset encoding;

    ByteAccumulator(int capacity, Charset encoding) {
      this.bytes = new byte[Math.min(16, capacity)];
      this.encoding = encoding;
    }

    void append(byte b) {
      ensureCapacity(length + 1);
      bytes[length++] = b;
    }

    void dumpTo(StringBuilder dest) {
      if (length != 0) {
        dest.append(new String(bytes, 0, length, encoding));
        length = 0;
      }
    }

    boolean isEmpty() {
      return length == 0;
    }

    private void ensureCapacity(int minCapacity) {
      int cap = bytes.length;
      if (cap >= minCapacity) {
        return;
      }
      int newCapacity = cap + (cap >> 1); // *1.5
      if (newCapacity < minCapacity) {
        // we are close to overflowing, grow by smaller steps
        newCapacity = minCapacity;
      }
      // in other cases, we will naturally throw an OOM from here
      bytes = Arrays.copyOf(bytes, newCapacity);
    }
  }

}
