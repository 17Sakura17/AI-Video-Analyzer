package com.example.server.task;

import com.example.server.dto.*;

public record VideoTask(String id, String key, Kind kind, long user, String request,
                        TaskEvent event, String result, int attempts, int sends) {
    public enum Kind { ANALYSIS, IMPORT }
    public record Message(String taskId, String taskKey) {}
    public record Outcome(Object value, boolean partial, String message) {}

    public Message envelope() { return new Message(id, key); }
    public String activeKey() { return "video:active:" + key; }
    public String completedKey() { return "video:completed:" + key; }
    public boolean terminal() { return event.terminal(); }
}
