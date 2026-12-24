package com.example.server.consumer;

import com.example.server.service.AnalysisWorker;
import com.example.server.task.TaskRunner;
import com.example.server.task.VideoTask;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.stereotype.Component;

@Component
@RocketMQMessageListener(topic = "${rocketmq.topic.video-analysis}", consumerGroup = "${rocketmq.consumer.group}",
        consumeThreadNumber = 4, consumeThreadMax = 4, consumeTimeout = 90, maxReconsumeTimes = 2)
public class VideoAnalysisConsumer implements RocketMQListener<VideoTask.Message> {
    private final TaskRunner runner;
    private final AnalysisWorker worker;

    public VideoAnalysisConsumer(TaskRunner runner, AnalysisWorker worker) {
        this.runner = runner;
        this.worker = worker;
    }

    @Override public void onMessage(VideoTask.Message message) {
        runner.consume(message, VideoTask.Kind.ANALYSIS, 3, worker);
    }
}
