package io.airlift.mcp;

import com.google.common.collect.ImmutableMap;
import com.google.common.reflect.TypeToken;
import io.airlift.http.client.HeaderName;
import io.airlift.http.client.Request;
import io.airlift.http.client.StringResponseHandler.StringResponse;
import io.airlift.http.server.HttpServerInfo;
import io.airlift.json.JsonCodecFactory;
import io.airlift.mcp.model.Icon;
import io.airlift.mcp.model.JsonRpcRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.google.inject.Scopes.SINGLETON;
import static io.airlift.http.client.HeaderNames.ACCEPT;
import static io.airlift.http.client.HeaderNames.CONTENT_TYPE;
import static io.airlift.http.client.JsonBodyGenerator.jsonBodyGenerator;
import static io.airlift.http.client.Request.Builder.preparePost;
import static io.airlift.http.client.StringResponseHandler.createStringResponseHandler;
import static io.airlift.mcp.TestingIdentityMapper.EXPECTED_IDENTITY;
import static io.airlift.mcp.TestingIdentityMapper.IDENTITY_HEADER;
import static io.airlift.mcp.model.Constants.HEADER_PROTOCOL_VERSION;
import static io.airlift.mcp.model.Constants.METADATA_CLIENT_CAPABILITIES;
import static io.airlift.mcp.model.Constants.METADATA_PROTOCOL_VERSION;
import static io.airlift.mcp.model.Constants.METADATA_SUBSCRIPTION_ID;
import static io.airlift.mcp.model.Constants.METHOD_SUBSCRIPTIONS_LISTEN;
import static io.airlift.mcp.model.Constants.NOTIFICATION_SUBSCRIPTIONS_ACKNOWLEDGED;
import static io.airlift.mcp.model.Protocol.PROTOCOL_MCP_2026_07_28;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS;

@TestInstance(PER_CLASS)
public class TestMcpSubscriptions
{
    private TestingServer testingServer;
    private JsonMapper jsonMapper;
    private JsonCodecFactory jsonCodecFactory;
    private URI uri;

    @BeforeAll
    public void setup()
    {
        testingServer = new TestingServer(ImmutableMap.of("mcp.event-streaming.timeout", "300ms", "mcp.resource-subscription.cache-period", "50ms"), Optional.empty(), builder -> builder
                .withIdentityMapper(TestingIdentity.class, binding -> binding.to(TestingIdentityMapper.class).in(SINGLETON))
                .addIcon("google", binding -> binding.toInstance(new Icon("https://example.com/favicon.ico")))
                .withAllInClass(TestingEndpoints.class)
                .build());
        jsonMapper = testingServer.injector().getInstance(JsonMapper.class);
        jsonCodecFactory = new JsonCodecFactory(jsonMapper);
        uri = testingServer.injector().getInstance(HttpServerInfo.class).getHttpUri().resolve("/mcp");
    }

    @AfterAll
    public void shutdown()
    {
        testingServer.close();
    }

    @Test
    public void testListenIsAcknowledgedWithTheRequestId()
    {
        for (Object requestId : List.of("listen-1", 7)) {
            List<Map<String, Object>> messages = listen(requestId);

            // first message: the acknowledgment, carrying the listen request's id
            Map<String, Object> acknowledgment = messages.getFirst();
            assertThat(acknowledgment).containsEntry("method", NOTIFICATION_SUBSCRIPTIONS_ACKNOWLEDGED);
            assertThat(map(map(acknowledgment.get("params")).get("_meta"))).containsEntry(METADATA_SUBSCRIPTION_ID, requestId);

            // last message: the graceful end, a complete result for the listen request carrying the same id
            Map<String, Object> end = messages.getLast();
            assertThat(end).containsEntry("id", requestId).doesNotContainKey("error");
            Map<String, Object> result = map(end.get("result"));
            assertThat(result).containsEntry("resultType", "complete");
            assertThat(map(result.get("_meta"))).containsEntry(METADATA_SUBSCRIPTION_ID, requestId);

            // nothing in between but changes, which this server has none of
            assertThat(messages).hasSize(2);
        }
    }

    private List<Map<String, Object>> listen(Object requestId)
    {
        Map<String, Object> params = ImmutableMap.of(
                "notifications", ImmutableMap.of("toolsListChanged", true),
                "_meta", ImmutableMap.of(
                        METADATA_PROTOCOL_VERSION, PROTOCOL_MCP_2026_07_28.value(),
                        METADATA_CLIENT_CAPABILITIES, ImmutableMap.of()));
        JsonRpcRequest<?> rpcRequest = JsonRpcRequest.buildRequest(requestId, METHOD_SUBSCRIPTIONS_LISTEN, params);

        Request request = preparePost().setUri(uri)
                .addHeader(CONTENT_TYPE, "application/json")
                .addHeader(ACCEPT, "application/json, text/event-stream")
                .addHeader(IDENTITY_HEADER, EXPECTED_IDENTITY)
                .addHeader(HeaderName.of(HEADER_PROTOCOL_VERSION), PROTOCOL_MCP_2026_07_28.value())
                .setBodyGenerator(jsonBodyGenerator(jsonCodecFactory.jsonCodec(new TypeToken<JsonRpcRequest<?>>() {}), rpcRequest))
                .build();

        StringResponse response = testingServer.httpClient().execute(request, createStringResponseHandler());
        assertThat(response.getStatusCode()).isEqualTo(200);
        assertThat(response.getHeader(CONTENT_TYPE)).hasValueSatisfying(type -> assertThat(type).startsWith("text/event-stream"));

        // each message is one SSE data line
        return response.getBody().lines()
                .filter(line -> line.startsWith("data: "))
                .map(line -> jsonMapper.readValue(line.substring("data: ".length()), new TypeReference<Map<String, Object>>() {}))
                .toList();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value)
    {
        assertThat(value).isInstanceOf(Map.class);
        return (Map<String, Object>) value;
    }
}
