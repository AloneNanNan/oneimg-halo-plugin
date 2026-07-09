package io.github.alonenannan.oneimg;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import run.halo.app.plugin.BasePlugin;

@Slf4j
@Component
public class OneImgPlugin extends BasePlugin {

    @Override
    public void start() {
        log.info("初春图床插件启动成功");
    }

    @Override
    public void stop() {
        log.info("初春图床插件已停止");
    }
}
