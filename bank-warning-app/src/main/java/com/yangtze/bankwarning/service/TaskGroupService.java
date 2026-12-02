package com.yangtze.bankwarning.service;

import com.yangtze.bankwarning.security.security.SecurityUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import java.util.*;

@Service
public class TaskGroupService {
    private final JdbcTemplate jdbc;
    public TaskGroupService(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    public List<Map<String,Object>> list() {
        return jdbc.queryForList("SELECT id, name, created_at FROM task_groups WHERE user_id = ? ORDER BY id DESC", SecurityUtils.getCurrentUserId());
    }
    public Map<String,Object> create(String name) {
        return jdbc.queryForMap("INSERT INTO task_groups(user_id,name) VALUES (?,?) RETURNING id,name,created_at", SecurityUtils.getCurrentUserId(), name.trim());
    }
    private void lockGroup(Long id, Long user) {
        if (jdbc.queryForList("SELECT id FROM task_groups WHERE id=? AND user_id=? FOR UPDATE",id,user).isEmpty())
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"任务组不存在或无权访问");
    }
    @Transactional
    public void dissolve(Long id) {
        Long user = SecurityUtils.getCurrentUserId();
        lockGroup(id,user);
        jdbc.update("UPDATE tasks SET group_id=NULL WHERE group_id=?",id);
        jdbc.update("DELETE FROM task_groups WHERE id=? AND user_id=?",id,user);
    }
    @Transactional
    public void move(String taskId, Long groupId) {
        Long user = SecurityUtils.getCurrentUserId();
        // Group lock precedes task update, matching dissolution lock order.
        if (groupId != null) lockGroup(groupId,user);
        if (jdbc.update("UPDATE tasks SET group_id=? WHERE task_id=? AND user_id=? AND deleted_at IS NULL",groupId,taskId,user) != 1)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,"任务不存在或无权访问");
    }
}
