package com.yangtze.bankwarning.controller;

import com.yangtze.bankwarning.service.TaskGroupService;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.Positive;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
@RequestMapping("/v0/bank")
public class TaskGroupController {
    private final TaskGroupService service;
    public TaskGroupController(TaskGroupService service) { this.service = service; }
    public record CreateRequest(@NotBlank @Size(max=100) String name) {}
    public record MoveRequest(@JsonProperty("group_id") @Positive Long groupId) {}
    @ExceptionHandler(org.springframework.web.server.ResponseStatusException.class)
    public org.springframework.http.ResponseEntity<?> handleStatus(org.springframework.web.server.ResponseStatusException e) {
        return org.springframework.http.ResponseEntity.status(e.getStatusCode()).body(
            Map.of("success",false,"error",Map.of("code","NOT_FOUND","message",e.getReason())));
    }
    @GetMapping("/task-groups")
    public Object list() { return Map.of("success",true,"groups",service.list()); }
    @PostMapping("/task-groups")
    public Object create(@Valid @RequestBody CreateRequest request) { return Map.of("success",true,"group",service.create(request.name())); }
    @DeleteMapping("/task-groups/{id}")
    public Object dissolve(@PathVariable Long id) { service.dissolve(id); return Map.of("success",true); }
    @PutMapping("/tasks/{taskId}/group")
    public Object move(@PathVariable String taskId,@Valid @RequestBody MoveRequest request) {
        service.move(taskId,request.groupId()); return Map.of("success",true);
    }
}
