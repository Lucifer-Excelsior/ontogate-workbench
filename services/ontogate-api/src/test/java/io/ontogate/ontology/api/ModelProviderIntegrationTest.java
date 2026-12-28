// SPDX-License-Identifier: Apache-2.0
package io.ontogate.ontology.api;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.mockito.Mockito.mock;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import com.sun.net.httpserver.HttpServer;
import com.fasterxml.jackson.databind.*;
import io.ontogate.ontology.semantic.ModelConnectionService;
import io.ontogate.ontology.security.*;
import io.ontogate.ontology.audit.AuditService;
import io.ontogate.ontology.solution.ConnectorSecretResolver;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest @AutoConfigureMockMvc @ActiveProfiles("test")
class ModelProviderIntegrationTest {
    static final String OWNER="urn:user:model-provider-owner";
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ModelConnectionService models;
    @Autowired JdbcTemplate jdbc;
    HttpServer server;
    String endpoint;
    AtomicInteger hits=new AtomicInteger(),code=new AtomicInteger(200);
    AtomicReference<String> response=new AtomicReference<>("{\"model\":\"mock\",\"choices\":[{\"message\":{\"content\":\"OK\"}}],\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2}}");
    AtomicReference<JsonNode> body=new AtomicReference<>();
    AtomicReference<Map<String,List<String>>> headers=new AtomicReference<>();
    AtomicReference<String> path=new AtomicReference<>();

    @BeforeEach void start() throws Exception {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{
            hits.incrementAndGet();path.set(exchange.getRequestURI().getPath());
            headers.set(new TreeMap<>(String.CASE_INSENSITIVE_ORDER));headers.get().putAll(exchange.getRequestHeaders());
            body.set(json.readTree(exchange.getRequestBody()));
            byte[] bytes=response.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(code.get(),bytes.length);exchange.getResponseBody().write(bytes);exchange.close();
        });server.start();endpoint="http://127.0.0.1:"+server.getAddress().getPort();
    }
    @AfterEach void stop(){server.stop(0);}
    JsonNode postJson(String url,Object value,int expected)throws Exception{return json.readTree(mvc.perform(post(url).header("X-Actor-Id",OWNER).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(value))).andExpect(status().is(expected)).andReturn().getResponse().getContentAsString());}
    String project()throws Exception{return postJson("/api/v1/projects",Map.of("name","Provider test","baseIri","https://example.org/provider-"+UUID.randomUUID()+"#","defaultLanguage","zh"),201).path("id").asText();}
    Map<String,Object> config(String provider,String url){return Map.of("name","Provider mock "+UUID.randomUUID(),"providerKind",provider,"endpoint",url,"modelName","mock-model","credentialAlias","TEST_MODEL","timeoutSeconds",5,"retryCount",0,"maxOutputTokens",100);}
    JsonNode connection(String p,String provider,String url)throws Exception{return postJson("/api/v1/projects/"+p+"/model-connections",config(provider,url),201);}
    JsonNode probe(String id)throws Exception{return postJson("/api/v1/model-connections/"+id+"/connection-tests",Map.of(),201);}

    @Test void openAiOfficialUsesCompletionBudgetAndBearer()throws Exception{
        String p=project();JsonNode c=connection(p,"OPENAI",endpoint+"/");String id=c.path("id").asText();
        assertThat(c.path("endpoint").asText()).isEqualTo(endpoint+"/v1/chat/completions");
        JsonNode result=probe(id);assertThat(result.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(path.get()).isEqualTo("/v1/chat/completions");
        assertThat(headers.get().get("Authorization")).containsExactly("Bearer test-bearer-secret");
        assertThat(body.get().has("max_completion_tokens")).isTrue();assertThat(body.get().has("max_tokens")).isFalse();assertThat(body.get().has("temperature")).isFalse();
        assertThat(body.get().path("messages").get(0).path("role").asText()).isEqualTo("system");
        assertThat(result.path("inputTokens").asInt()).isEqualTo(3);
        assertThat(result.path("capabilities").path("protocol").asText()).isEqualTo("OPENAI_CHAT_COMPLETIONS");
        assertThat(models.generateStructured(p,id,"system","user",new Actor(OWNER,"owner")).answer()).isEqualTo("OK");
        assertThat(body.get().path("max_completion_tokens").asInt()).isEqualTo(100);
    }
    @Test void anthropicUsesNativeHeadersSystemTextBlocksAndUsage()throws Exception{
        response.set("{\"model\":\"claude-mock\",\"content\":[{\"type\":\"thinking\",\"thinking\":\"private\"},{\"type\":\"text\",\"text\":\"hello \"},{\"type\":\"text\",\"text\":\"world\"}],\"usage\":{\"input_tokens\":11,\"output_tokens\":7}}");
        String p=project();JsonNode c=connection(p,"ANTHROPIC",endpoint+"/v1/");String id=c.path("id").asText();
        var result=models.generateStructured(p,id,"instructions","material",new Actor(OWNER,"owner"));
        assertThat(result.answer()).isEqualTo("hello world");assertThat(result.inputTokens()).isEqualTo(11);assertThat(result.outputTokens()).isEqualTo(7);
        assertThat(path.get()).isEqualTo("/v1/messages");assertThat(headers.get().get("x-api-key")).containsExactly("test-bearer-secret");
        assertThat(headers.get().get("anthropic-version")).containsExactly("2023-06-01");assertThat(headers.get()).doesNotContainKey("Authorization");
        assertThat(body.get().path("system").asText()).isEqualTo("instructions");assertThat(body.get().path("messages").size()).isEqualTo(1);assertThat(body.get().path("messages").get(0).path("role").asText()).isEqualTo("user");
        assertThat(body.get().path("max_tokens").asInt()).isEqualTo(100);assertThat(body.get().has("max_completion_tokens")).isFalse();
        JsonNode test=probe(id);assertThat(test.path("capabilities").path("openaiCompatible").asBoolean()).isFalse();assertThat(test.path("capabilities").path("protocol").asText()).isEqualTo("ANTHROPIC_MESSAGES");
    }
    @Test void compatibleProvidersKeepLegacyPayload()throws Exception{
        String p=project();for(String provider:List.of("OPENAI_COMPATIBLE","DASHSCOPE_COMPATIBLE","OLLAMA_COMPATIBLE")){
            probe(connection(p,provider,endpoint+"/v1/chat/completions").path("id").asText());
            assertThat(body.get().path("max_tokens").asInt()).isEqualTo(256);
            assertThat(path.get()).isEqualTo("/v1/chat/completions");assertThat(body.get().has("max_tokens")).isTrue();assertThat(body.get().has("temperature")).isTrue();assertThat(body.get().has("max_completion_tokens")).isFalse();
        }
    }
    @Test void failuresAreClassifiedWithoutLeakingRemoteBodies()throws Exception{
        String p=project();for(String provider:List.of("OPENAI","ANTHROPIC")){
            String id=connection(p,provider,endpoint).path("id").asText();
            for(int httpCode:List.of(401,429)){
                code.set(httpCode);response.set("sensitive-provider-response-and-key");JsonNode test=probe(id);
                assertThat(test.path("status").asText()).isEqualTo("FAILED");assertThat(test.path("httpStatus").asInt()).isEqualTo(httpCode);
                assertThat(test.path("errorCategory").asText()).isEqualTo(httpCode==429?"REMOTE_RETRYABLE":"REMOTE_REJECTED");assertThat(test.toString()).doesNotContain("sensitive-provider");
            }
            code.set(200);for(String malformed:List.of("{not-json-sensitive","null","{}","{\"content\":[{\"type\":\"tool_use\"}]}")){
                response.set(malformed);JsonNode test=probe(id);assertThat(test.path("errorCategory").asText()).isEqualTo("INVALID_RESPONSE");assertThat(test.toString()).doesNotContain("not-json-sensitive");
            }
        }
    }
    @Test void unsafeUrlsAndInactiveConnectionsCannotSendRequests()throws Exception{
        String p=project();for(String bad:List.of(endpoint+"?api_key=secret",endpoint+"#secret","http://user:secret@127.0.0.1/v1"))postJson("/api/v1/projects/"+p+"/model-connections",config("OPENAI",bad),422);
        String id=connection(p,"OPENAI",endpoint).path("id").asText();
        jdbc.update("UPDATE ai_model_connections SET status='DISABLED' WHERE id=?",id);postJson("/api/v1/model-connections/"+id+"/connection-tests",Map.of(),422);
        jdbc.update("UPDATE ai_model_connections SET status='ARCHIVED' WHERE id=?",id);postJson("/api/v1/model-connections/"+id+"/connection-tests",Map.of(),422);assertThat(hits.get()).isZero();
        ModelConnectionService production=new ModelConnectionService(mock(JdbcTemplate.class),mock(ProjectAccessService.class),mock(ConnectorSecretResolver.class),mock(AuditService.class),json,false);
        assertThatThrownBy(()->production.create(p,"x","OPENAI",endpoint,"model","TEST_MODEL",5,0,100,0,null,"PRODUCTION_ELIGIBLE",new Actor(OWNER,"owner"))).isInstanceOf(AccessDeniedException.class).hasMessageContaining("HTTPS");
    }
}
