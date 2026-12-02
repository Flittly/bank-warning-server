package com.yangtze.bankwarning.service;

import com.yangtze.bankwarning.security.security.SecurityUtils;
import com.yangtze.bankwarning.controller.TaskGroupController;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.http.MediaType;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="TASK_GROUP_DB_TEST", matches="true")
class TaskGroupIntegrationTest {
 @Test void httpAndDatabaseLifecycle() {
  var ds = new DriverManagerDataSource("jdbc:postgresql://localhost:5432/bank_risk_db", "postgres", System.getenv("PGPASSWORD"));
  var jdbc = new JdbcTemplate(ds);
  Long owner = jdbc.queryForObject("SELECT min(id) FROM users",Long.class);
  assertNotNull(owner);
  var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
  tx.executeWithoutResult(status -> {
   status.setRollbackOnly();
   try (var security = Mockito.mockStatic(SecurityUtils.class)) {
    security.when(SecurityUtils::getCurrentUserId).thenReturn(owner);
    var service = new TaskGroupService(jdbc);
    var mvc = MockMvcBuilders.standaloneSetup(new TaskGroupController(service)).build();
    var a = ((Number)service.create("组 A").get("id")).longValue();
    var b = ((Number)service.create("组 B").get("id")).longValue();
    String task = "group-test-" + java.util.UUID.randomUUID();
    jdbc.update("INSERT INTO tasks(task_id,task_name,bank_ids,user_id) VALUES (?,?,'[]'::jsonb,?)",task,"测试任务",owner);
    assertNull(jdbc.queryForMap("SELECT group_id FROM tasks WHERE task_id=?",task).get("group_id"));
    mvc.perform(put("/v0/bank/tasks/"+task+"/group").contentType(MediaType.APPLICATION_JSON).content("{\"group_id\":"+a+"}")).andExpect(status().isOk());
    service.move(task,b);
    assertEquals(b,((Number)jdbc.queryForMap("SELECT group_id FROM tasks WHERE task_id=?",task).get("group_id")).longValue());
    service.move(task,null);
    service.move(task,b);
    security.when(SecurityUtils::getCurrentUserId).thenReturn(987654322L);
    assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> service.move(task,b));
    assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> service.dissolve(b));
    mvc.perform(put("/v0/bank/tasks/"+task+"/group").contentType(MediaType.APPLICATION_JSON).content("{\"group_id\":"+b+"}")).andExpect(status().isNotFound());
    security.when(SecurityUtils::getCurrentUserId).thenReturn(owner);
    mvc.perform(delete("/v0/bank/task-groups/"+b)).andExpect(status().isOk());
    assertNull(jdbc.queryForMap("SELECT group_id FROM tasks WHERE task_id=?",task).get("group_id"));
    assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM tasks WHERE task_id=?",Integer.class,task));
    mvc.perform(get("/v0/bank/task-groups")).andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
    mvc.perform(post("/v0/bank/task-groups").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"  \"}")).andExpect(status().isBadRequest());
   } catch (Exception e) { throw new RuntimeException(e); }
  });
 }
}
