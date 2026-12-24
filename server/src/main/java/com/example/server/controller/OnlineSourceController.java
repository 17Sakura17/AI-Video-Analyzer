package com.example.server.controller;

import com.example.server.common.Result;
import com.example.server.service.AuthService;
import com.example.server.source.OnlineSourceService;
import com.example.server.source.OnlineSourceStore;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/media/source")
public class OnlineSourceController {
    private final OnlineSourceService sources;

    public OnlineSourceController(OnlineSourceService sources) { this.sources = sources; }

    @GetMapping
    public Result<OnlineSourceStore.Detail> detail(@RequestParam Long id,
            @RequestParam(defaultValue = "0") int offset, @RequestParam(defaultValue = "20") int limit,
            @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId, HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        return Result.ok(sources.read(id, userId, offset, limit));
    }

    @PostMapping("/refresh")
    public Result<Void> refresh(@RequestParam Long id, @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
        sources.refresh(id, userId);
        return Result.ok();
    }
}
