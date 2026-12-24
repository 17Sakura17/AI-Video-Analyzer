package com.example.server.consumer;

import com.example.server.service.VideoImportDispatchService;
import com.example.server.task.TaskRunner;
import com.example.server.task.VideoTask;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.stereotype.Component;

@Component
@RocketMQMessageListener(topic = "${rocketmq.topic.video-import}", consumerGroup = "${rocketmq.consumer.import-group}",
        consumeThreadNumber = 2, consumeThreadMax = 2, consumeTimeout = 45, maxReconsumeTimes = 1)
public class VideoImportConsumer implements RocketMQListener<VideoTask.Message> {
    private final TaskRunner runner;
    private final VideoImportDispatchService worker;

    public VideoImportConsumer(TaskRunner runner, VideoImportDispatchService worker) {
        this.runner = runner;
        this.worker = worker;
    }

    @Override public void onMessage(VideoTask.Message message) {
        runner.consume(message, VideoTask.Kind.IMPORT, 2, worker);
    }
}
