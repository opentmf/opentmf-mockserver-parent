package org.opentmf.mockserver.callback;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.opentmf.mockserver.util.Constants.CACHE_DURATION_MILLIS;
import static org.opentmf.mockserver.util.Constants.THREE_SECONDS;

import io.hypersistence.tsid.TSID;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.commons.lang3.RandomStringUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import org.opentmf.mockserver.model.RequestContext;
import org.opentmf.mockserver.util.JacksonUtil;
import org.opentmf.mockserver.util.PayloadCache;
import tools.jackson.databind.JsonNode;
import uk.org.webcompere.systemstubs.environment.EnvironmentVariables;
import uk.org.webcompere.systemstubs.jupiter.SystemStub;
import uk.org.webcompere.systemstubs.jupiter.SystemStubsExtension;
import uk.org.webcompere.systemstubs.properties.SystemProperties;

/**
 * The opt-in PATCH guard: a PATCH (JSON Patch or Merge Patch) on a stored entry whose configured
 * field holds the configured value answers the configured refusal and writes nothing. Off when
 * neither {@code PATCH_GUARD_CONFIG} nor {@code patch.guard.config.path} is set.
 */
@ExtendWith(SystemStubsExtension.class)
class PatchGuardCallbackTests {

  private static final String VARIABLE = "PATCH_GUARD_CONFIG";
  private static final String PROPERTY = "patch.guard.config.path";
  private static final String MERGE_PATCH = "{\"name\":\"patched\"}";
  private static final String JSON_PATCH = "[{\"op\":\"replace\",\"path\":\"/name\",\"value\":\"patched\"}]";
  private static final PayloadCache CACHE = PayloadCache.getInstance();

  @SystemStub
  private final EnvironmentVariables environment =
      new EnvironmentVariables(CACHE_DURATION_MILLIS, THREE_SECONDS);

  @SystemStub private final SystemProperties properties = new SystemProperties();

  @TempDir private Path dir;

  private String domain;
  private String id;

  @BeforeEach
  void storeAnArchivedEntry() {
    domain = "guarded" + RandomStringUtils.insecure().nextAlphabetic(6).toLowerCase();
    id = TSID.Factory.getTsid().toString();
    HttpResponse created =
        new DynamicPostCallback()
            .handle(
                new HttpRequest()
                    .withMethod("POST")
                    .withPath("/" + domain)
                    .withBody(
                        "{\"id\":\"" + id + "\",\"name\":\"original\",\"category\":\"archived\"}"));
    assertEquals(201, created.getStatusCode());
  }

  // (a)
  @Test
  void jsonPatchOnAGuardedEntryAnswersTheConfiguredRefusalAndWritesNothing() throws IOException {
    guard(entry(domain, "/category", "\"archived\"", ",\"status\":422,\"message\":\"m1\",\"reason\":\"r1\""));
    JsonNode before = stored().deepCopy();

    HttpResponse response = jsonPatch(null);

    assertEquals(422, response.getStatusCode());
    JsonNode body = JacksonUtil.readAsTree(response.getBodyAsString());
    assertEquals(422, body.get("code").asInt());
    assertEquals("m1", body.get("message").asString());
    assertEquals("r1", body.get("reason").asString());
    assertEquals("Unprocessable Entity", body.get("status").asString());
    assertEquals(before, stored());
  }

  // (b)
  @Test
  void mergePatchOnAGuardedEntryAnswersTheConfiguredRefusalAndWritesNothing() throws IOException {
    guard(entry(domain, "/category", "\"archived\"", ",\"status\":423,\"message\":\"m2\""));
    JsonNode before = stored().deepCopy();

    HttpResponse response = mergePatch(null);

    assertEquals(423, response.getStatusCode());
    assertEquals("m2", JacksonUtil.readAsTree(response.getBodyAsString()).get("message").asString());
    assertEquals(before, stored());
  }

  // the defaults: 409 and a message naming the field and the value
  @Test
  void anEntryWithoutStatusOrMessageAnswers409NamingTheFieldAndTheValue() throws IOException {
    guard(entry(domain, "/category", "\"archived\"", ""));

    HttpResponse response = jsonPatch(null);

    assertEquals(409, response.getStatusCode());
    JsonNode body = JacksonUtil.readAsTree(response.getBodyAsString());
    assertEquals(409, body.get("code").asInt());
    assertEquals("PATCH refused: /category is \"archived\".", body.get("message").asString());
  }

  // (c)
  @Test
  void aStoredValueThatDiffersIsPatchedAsToday() throws IOException {
    guard(entry(domain, "/category", "\"active\"", ""));

    assertEquals(200, jsonPatch(null).getStatusCode());
    assertEquals(200, mergePatch(null).getStatusCode());
    assertEquals("patched", stored().get("name").asString());
  }

  // a field the stored entry does not carry never matches
  @Test
  void aFieldTheEntryDoesNotCarryNeverMatches() throws IOException {
    guard(entry(domain, "/lifecycle/phase", "\"archived\"", ""));

    assertEquals(200, jsonPatch(null).getStatusCode());
  }

  // (d)
  @Test
  void aGuardOfAnotherResourceHasNoEffect() throws IOException {
    guard(entry("other/resource", "/category", "\"archived\"", ""));

    assertEquals(200, mergePatch(null).getStatusCode());
  }

  // the domain is compared as the cache keys it: without its leading or trailing slash
  @Test
  void theDomainMatchesWithALeadingSlash() throws IOException {
    guard(entry("/" + domain + "/", "/category", "\"archived\"", ""));

    assertEquals(409, jsonPatch(null).getStatusCode());
  }

  // (e)
  @Test
  void putAndDeleteOnAGuardedEntryAreNotRefused() throws IOException {
    guard(entry(domain, "/category", "\"archived\"", ""));

    HttpResponse put =
        new DynamicPutCallback()
            .handle(
                request("PUT", null)
                    .withBody("{\"id\":\"" + id + "\",\"name\":\"put\",\"category\":\"archived\"}"));
    assertEquals(200, put.getStatusCode());
    assertEquals("put", stored().get("name").asString());

    assertEquals(204, new DynamicDeleteCallback().handle(request("DELETE", null)).getStatusCode());
    assertNull(stored());
  }

  // (f) the loader's own answers come first: a missing entry is a 404, not the refusal
  @Test
  void aMissingEntryIsNotFoundBeforeTheGuardIsAsked() throws IOException {
    guard(entry(domain, "/category", "\"archived\"", ""));

    HttpResponse response =
        new DynamicJsonPatchCallback()
            .handle(
                new HttpRequest()
                    .withMethod("PATCH")
                    .withPath("/" + domain + "/" + TSID.Factory.getTsid())
                    .withBody(JSON_PATCH));

    assertEquals(404, response.getStatusCode());
  }

  // (f) ... and an idempotent replay answers before the guard is asked
  @Test
  void anIdempotentReplayAnswersBeforeTheGuardIsAsked() throws IOException {
    putCategory("active");
    assertEquals(200, mergePatch("key-" + id).getStatusCode());
    putCategory("archived");
    guard(entry(domain, "/category", "\"archived\"", ""));

    HttpResponse replay = mergePatch("key-" + id);

    assertEquals(200, replay.getStatusCode());
    assertEquals("true", replay.getFirstHeader("X-Idempotent-Replay"));
  }

  // (g)
  @ParameterizedTest
  @ValueSource(
      strings = {
        "{}",
        "[1]",
        "[{\"field\":\"/category\",\"value\":\"archived\"}]",
        "[{\"domain\":\"d\",\"value\":\"archived\"}]",
        "[{\"domain\":\"d\",\"field\":\"category\",\"value\":\"archived\"}]",
        "[{\"domain\":\"d\",\"field\":\"/category\"}]",
        "[{\"domain\":\"d\",\"field\":\"/category\",\"value\":\"archived\",\"status\":200}]",
        "[{\"domain\":\"d\",\"field\":\"/category\",\"value\":\"archived\",\"status\":499}]",
        "[{\"domain\":\"d\",\"field\":\"/category\",\"value\":\"archived\",\"status\":\"409\"}]",
        "[{\"domain\":\"d\",\"field\":\"/category\",\"value\":\"archived\",\"mesage\":\"typo\"}]",
        "[{\"domain\":\" \",\"field\":\"/category\",\"value\":\"archived\"}]",
        "not json"
      })
  void aMalformedConfigurationAnswers500NamingTheVariableAndWritesNothing(String content)
      throws IOException {
    Path file = dir.resolve("guards.json");
    Files.writeString(file, content);
    environment.set(VARIABLE, file.toString());
    JsonNode before = stored().deepCopy();

    for (HttpResponse response : new HttpResponse[] {jsonPatch(null), mergePatch(null)}) {
      assertEquals(500, response.getStatusCode(), content);
      String message =
          JacksonUtil.readAsTree(response.getBodyAsString()).get("message").asString();
      assertTrue(message.contains(VARIABLE), message);
    }
    assertEquals(before, stored());
  }

  // (g) a malformed entry does not hide behind an earlier entry that matches
  @Test
  void aMalformedEntryAfterAMatchingOneStillAnswers500() throws IOException {
    guard(entry(domain, "/category", "\"archived\"", ""), "{\"domain\":\"d\"}");

    assertEquals(500, jsonPatch(null).getStatusCode());
  }

  // (g) a configured path that names no file is malformed too, never "no guard"
  @Test
  void aConfiguredPathWithoutAFileAnswers500() {
    environment.set(VARIABLE, dir.resolve("absent.json").toString());

    HttpResponse response = mergePatch(null);

    assertEquals(500, response.getStatusCode());
    assertTrue(response.getBodyAsString().contains(VARIABLE));
  }

  // the system property names the file as well, and wins over the variable
  @Test
  void theSystemPropertyNamesTheFileAndWinsOverTheVariable() throws IOException {
    Path file = dir.resolve("by-property.json");
    Files.writeString(file, "[" + entry(domain, "/category", "\"archived\"", "") + "]");
    environment.set(VARIABLE, dir.resolve("absent.json").toString());
    properties.set(PROPERTY, file.toString());

    assertEquals(409, jsonPatch(null).getStatusCode());
  }

  // (h)
  @Test
  void aRefusalIsNotStoredForReplay() throws IOException {
    guard(entry(domain, "/category", "\"archived\"", ""));
    assertEquals(409, mergePatch("key-" + id).getStatusCode());

    putCategory("active");
    HttpResponse retry = mergePatch("key-" + id);

    assertEquals(200, retry.getStatusCode());
    assertTrue(retry.getFirstHeader("X-Idempotent-Replay").isEmpty());
  }

  // (i)
  @Test
  void withoutConfigurationEveryPatchIsAppliedAsToday() {
    assertEquals(200, jsonPatch(null).getStatusCode());
    assertEquals(200, mergePatch(null).getStatusCode());
    assertEquals("patched", stored().get("name").asString());
  }

  private static String entry(String domain, String field, String value, String rest) {
    return "{\"domain\":\""
        + domain
        + "\",\"field\":\""
        + field
        + "\",\"value\":"
        + value
        + rest
        + "}";
  }

  private void guard(String... entries) throws IOException {
    Path file = dir.resolve("guards.json");
    Files.writeString(file, "[" + String.join(",", entries) + "]");
    environment.set(VARIABLE, file.toString());
  }

  private HttpRequest request(String method, String idempotencyKey) {
    HttpRequest request = new HttpRequest().withMethod(method).withPath("/" + domain + "/" + id);
    if (idempotencyKey != null) {
      request.withHeader("Idempotency-Key", idempotencyKey);
    }
    return request;
  }

  private HttpResponse jsonPatch(String idempotencyKey) {
    return new DynamicJsonPatchCallback()
        .handle(request("PATCH", idempotencyKey).withBody(JSON_PATCH));
  }

  private HttpResponse mergePatch(String idempotencyKey) {
    return new DynamicMergePatchCallback()
        .handle(request("PATCH", idempotencyKey).withBody(MERGE_PATCH));
  }

  private void putCategory(String category) {
    HttpResponse put =
        new DynamicPutCallback()
            .handle(
                request("PUT", null)
                    .withBody(
                        "{\"id\":\"" + id + "\",\"name\":\"original\",\"category\":\"" + category + "\"}"));
    assertEquals(200, put.getStatusCode());
  }

  private JsonNode stored() {
    HttpRequest request = request("GET", null);
    return CACHE.get(RequestContext.initialize(request, true, null));
  }
}
