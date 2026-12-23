package io.agentflow.approval;

import io.agentflow.auth.AuthService;
import io.agentflow.common.JsonUtil;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static io.agentflow.support.MutationRequests.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 超长内容须在接口边界返回可处理的校验错误，不能落到数据库后变成服务端故障。
 * @author owlzhangfq@gmail.com
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:request-length;DB_CLOSE_DELAY=-1", "agentflow.auth.demo-enabled=true"})
@AutoConfigureMockMvc
class RequestLengthIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired AuthService auth;
    @Autowired JsonUtil json;

    @ParameterizedTest
    @CsvSource({"title,256", "businessNo,128", "processKey,128"})
    void overlongApplicationFieldsAreRejectedAtTheBoundary(String field, int maximum) throws Exception {
        create(field, "长".repeat(maximum + 1)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void valuesAtTheLimitAreAccepted() throws Exception {
        create("title", "长".repeat(256)).andExpect(status().isCreated());
        create("businessNo", "n".repeat(92) + UUID.randomUUID()).andExpect(status().isCreated());
    }

    @Test
    void overlongOpinionsAreRejectedBeforeTheTaskIsRead() throws Exception {
        send("/api/v1/tasks/missing/actions", Map.of("action", "APPROVE", "comment", "见".repeat(2001), "expectedVersion", 1))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        send("/api/v1/tasks/missing/actions", Map.of("action", "APPROVE", "comment", "见".repeat(2000), "expectedVersion", 1))
                .andExpect(status().isNotFound());
    }

    private org.springframework.test.web.servlet.ResultActions create(String field, String value) throws Exception {
        var body = new HashMap<String, Object>(Map.of("businessNo", UUID.randomUUID().toString(), "processKey", "expense-reimbursement", "definitionVersion", 1,
                "title", "长度校验", "payload", Map.of("amount", 1)));
        body.put(field, value);
        return send("/api/v1/applications", body);
    }
    private org.springframework.test.web.servlet.ResultActions send(String path, Map<String, Object> body) throws Exception {
        return mvc.perform(post(path).header("Authorization", "Bearer " + auth.login("demo", "manager", "demo").token())
                .contentType(MediaType.APPLICATION_JSON).content(json.write(body)));
    }
}
