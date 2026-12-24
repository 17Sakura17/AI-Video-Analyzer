package com.example.server.controller;

import com.example.server.common.Result;
import com.example.server.service.LibraryAnalysisService;
import com.example.server.service.LibraryAnalysisService.Job;
import com.example.server.service.VideoLibraryService;
import com.example.server.service.VideoLibraryService.Library;
import com.example.server.service.VideoLibraryService.Question;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

import static com.example.server.service.AuthService.REQUEST_USER_ID;

@RestController
@RequestMapping("/media/libraries")
public class VideoLibraryController {
    private final VideoLibraryService libraries;
    private final LibraryAnalysisService analysis;

    public VideoLibraryController(VideoLibraryService libraries, LibraryAnalysisService analysis) {
        this.libraries = libraries;
        this.analysis = analysis;
    }

    @GetMapping
    public Result<List<Library>> list(@RequestAttribute(REQUEST_USER_ID) Long user) {
        return Result.ok(libraries.list(user));
    }

    @PostMapping
    public Result<Library> create(@RequestAttribute(REQUEST_USER_ID) Long user, @RequestParam String name) {
        return Result.ok(libraries.create(user, name));
    }

    @DeleteMapping("/{library}")
    public Result<Void> delete(@RequestAttribute(REQUEST_USER_ID) Long user, @PathVariable long library) {
        libraries.delete(user, library);
        return Result.ok();
    }

    @PostMapping("/{library}/members/{media}")
    public Result<Void> add(@RequestAttribute(REQUEST_USER_ID) Long user, @PathVariable long library,
                            @PathVariable long media) {
        libraries.change(user, library, media, true);
        return Result.ok();
    }

    @DeleteMapping("/{library}/members/{media}")
    public Result<Void> remove(@RequestAttribute(REQUEST_USER_ID) Long user, @PathVariable long library,
                               @PathVariable long media) {
        libraries.change(user, library, media, false);
        return Result.ok();
    }

    @PostMapping("/{library}/jobs")
    public Result<Job> submit(@RequestAttribute(REQUEST_USER_ID) Long user, @PathVariable long library,
                              @RequestBody Question question) {
        return Result.ok(analysis.submit(user, library, question));
    }

    @GetMapping("/{library}/jobs/{id}")
    public Result<Job> status(@RequestAttribute(REQUEST_USER_ID) Long user, @PathVariable long library,
                              @PathVariable String id) {
        return Result.ok(analysis.status(user, library, id));
    }

    @GetMapping(value="/{library}/jobs/{id}/events", produces="text/event-stream")
    public SseEmitter events(@RequestAttribute(REQUEST_USER_ID) Long user, @PathVariable long library,
                             @PathVariable String id) {
        return analysis.subscribe(user, library, id);
    }
}
