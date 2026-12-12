package org.opentmf.mockserver.util;

import static org.opentmf.mockserver.util.Constants.PATCH_GUARD_CONFIG;
import static org.opentmf.mockserver.util.ErrorResponseUtil.getErrorResponse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.apache.commons.lang3.StringUtils;
import org.mockserver.model.HttpResponse;
import org.mockserver.model.HttpStatusCode;
import org.opentmf.mockserver.model.Error;
import org.opentmf.mockserver.model.RequestContext;
import tools.jackson.core.JsonPointer;
import tools.jackson.databind.JsonNode;

/**
 * An opt-in write guard for PATCH: a JSON Patch or Merge Patch on a stored entry whose configured
 * field holds the configured value is refused with a configured status, and nothing is written.
 *
 * <p>The guard is off unless a configuration file is named, by the system property {@value
 * #PROPERTY} or else the environment variable {@code PATCH_GUARD_CONFIG}. The file holds a JSON
 * array of entries:
 *
 * <pre>{@code
 * [
 *   {
 *     "domain": "tmf-api/exampleManagement/v4/example",
 *     "field": "/state",
 *     "value": "closed",
 *     "status": 409,
 *     "message": "A closed example cannot be changed.",
 *     "reason": "closed"
 *   }
 * ]
 * }</pre>
 *
 * <ul>
 *   <li>{@code domain} – the resource, as the cache keys it: the request path without its id and
 *       without a leading or trailing slash.
 *   <li>{@code field} – a JSON Pointer into the STORED entry.
 *   <li>{@code value} – compared with the stored value as JSON (a string, a number, a boolean, an
 *       object or an array); a field the entry does not carry never matches.
 *   <li>{@code status} – optional, a 4xx or 5xx status MockServer knows; {@code 409} when absent.
 *   <li>{@code message}, {@code reason} – optional, the body's own fields; the message names the
 *       field and the value when absent.
 * </ul>
 *
 * <p>The refusal is the library's error body and is not stored for an idempotent replay. A file
 * that cannot be read, or an entry this class cannot read exactly, answers {@code 500} naming the
 * variable: it never passes the PATCH silently. The file is read on every PATCH while it is
 * named, so an edit takes effect on the next request.
 */
public final class PatchGuard {

  /** The system property that names the configuration file; it wins over the variable. */
  public static final String PROPERTY = "patch.guard.config.path";

  private static final String DOMAIN = "domain";
  private static final String FIELD = "field";
  private static final String VALUE = "value";
  private static final String STATUS = "status";
  private static final String MESSAGE = "message";
  private static final String REASON = "reason";
  private static final Set<String> KEYS = Set.of(DOMAIN, FIELD, VALUE, STATUS, MESSAGE, REASON);

  private PatchGuard() {}

  /**
   * The response that refuses this PATCH, or {@code null} when it may proceed.
   *
   * @param ctx the request context of the PATCH
   * @param stored the stored entry the PATCH would change
   * @return the refusal, a {@code 500} naming the variable for a malformed configuration, or
   *     {@code null}
   */
  public static HttpResponse refusal(RequestContext ctx, JsonNode stored) {
    String path = System.getProperty(PROPERTY, System.getenv(PATCH_GUARD_CONFIG));
    if (StringUtils.isBlank(path)) {
      return null;
    }
    try {
      return refusal(read(path), normalize(ctx.getDomain()), stored);
    } catch (InvalidGuardException e) {
      return getErrorResponse(
          HttpStatusCode.INTERNAL_SERVER_ERROR_500,
          "Invalid " + PATCH_GUARD_CONFIG + " [" + path + "]: " + e.getMessage());
    }
  }

  private static JsonNode read(String path) {
    String content;
    try {
      content = Files.readString(Path.of(path));
    } catch (IOException | RuntimeException e) {
      throw new InvalidGuardException("the file cannot be read (" + e.getMessage() + ").");
    }
    JsonNode entries;
    try {
      entries = JacksonUtil.readAsTree(content);
    } catch (IllegalArgumentException e) {
      throw new InvalidGuardException("the file is not JSON.");
    }
    if (entries == null || !entries.isArray()) {
      throw new InvalidGuardException("expected a JSON array of entries.");
    }
    return entries;
  }

  private static HttpResponse refusal(JsonNode entries, String domain, JsonNode stored) {
    HttpResponse refusal = null;
    for (int i = 0; i < entries.size(); i++) {
      // every entry is checked, so a malformed one never hides behind an earlier match
      Guard guard = Guard.of(entries.get(i), i);
      if (refusal == null && guard.matches(domain, stored)) {
        refusal = guard.response();
      }
    }
    return refusal;
  }

  private static String normalize(String domain) {
    return StringUtils.strip(StringUtils.trimToEmpty(domain), "/");
  }

  private record Guard(
      String domain,
      JsonPointer field,
      JsonNode value,
      HttpStatusCode status,
      String message,
      String reason) {

    static Guard of(JsonNode entry, int index) {
      String at = "entry " + index + ": ";
      if (entry == null || !entry.isObject()) {
        throw new InvalidGuardException(at + "expected a JSON object.");
      }
      for (String key : entry.propertyNames()) {
        if (!KEYS.contains(key)) {
          throw new InvalidGuardException(at + "unknown key [" + key + "].");
        }
      }
      String domain = normalize(text(entry, DOMAIN, at, true));
      if (domain.isEmpty()) {
        throw new InvalidGuardException(at + "'domain' is blank.");
      }
      String field = text(entry, FIELD, at, true);
      JsonPointer pointer;
      try {
        pointer = JsonPointer.compile(field);
      } catch (IllegalArgumentException e) {
        throw new InvalidGuardException(at + "'field' is not a JSON Pointer [" + field + "].");
      }
      if (pointer.matches()) {
        throw new InvalidGuardException(at + "'field' must name a field, not the whole entry.");
      }
      if (!entry.has(VALUE)) {
        throw new InvalidGuardException(at + "'value' is missing.");
      }
      return new Guard(
          domain,
          pointer,
          entry.get(VALUE),
          status(entry, at),
          text(entry, MESSAGE, at, false),
          text(entry, REASON, at, false));
    }

    boolean matches(String requestDomain, JsonNode stored) {
      if (!domain.equals(requestDomain) || stored == null) {
        return false;
      }
      JsonNode actual = stored.at(field);
      return !actual.isMissingNode() && actual.equals(value);
    }

    HttpResponse response() {
      String text =
          message != null
              ? message
              : "PATCH refused: " + field + " is " + JacksonUtil.writeAsString(value) + ".";
      return getErrorResponse(
          status, new Error(text, reason, status.code(), status.reasonPhrase()));
    }

    private static HttpStatusCode status(JsonNode entry, String at) {
      if (!entry.has(STATUS)) {
        return HttpStatusCode.CONFLICT_409;
      }
      JsonNode node = entry.get(STATUS);
      HttpStatusCode status = node.isInt() ? HttpStatusCode.code(node.asInt()) : null;
      if (status == null || status.code() < 400 || status.code() > 599) {
        throw new InvalidGuardException(
            at + "'status' must be a 4xx or 5xx status code, got [" + node + "].");
      }
      return status;
    }

    private static String text(JsonNode entry, String key, String at, boolean required) {
      JsonNode node = entry.get(key);
      if (node == null) {
        if (required) {
          throw new InvalidGuardException(at + "'" + key + "' is missing.");
        }
        return null;
      }
      if (!node.isString()) {
        throw new InvalidGuardException(at + "'" + key + "' must be a string.");
      }
      return node.asString();
    }
  }

  private static final class InvalidGuardException extends RuntimeException {
    InvalidGuardException(String message) {
      super(message);
    }
  }
}
