package com.medianexus.orchestrator;

import com.medianexus.orchestrator.config.AdultRclonePilotProperties;
import com.medianexus.orchestrator.config.AuthProperties;
import com.medianexus.orchestrator.config.BangumiProperties;
import com.medianexus.orchestrator.config.BooksProperties;
import com.medianexus.orchestrator.config.AutoSymlinkProperties;
import com.medianexus.orchestrator.config.AutoBangumiProperties;
import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.config.DatabaseSshTunnelProperties;
import com.medianexus.orchestrator.config.EmbyProperties;
import com.medianexus.orchestrator.config.OpenListProperties;
import com.medianexus.orchestrator.config.PikPakPatProperties;
import com.medianexus.orchestrator.config.PanSouProperties;
import com.medianexus.orchestrator.config.ProwlarrProperties;
import com.medianexus.orchestrator.config.QasProperties;
import com.medianexus.orchestrator.config.SubtitleUploadProperties;
import com.medianexus.orchestrator.config.TelegramWorkerProperties;
import com.medianexus.orchestrator.config.TmdbProperties;
import com.medianexus.orchestrator.config.UserQuotaProperties;
import com.medianexus.orchestrator.config.WeComProperties;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

@MapperScan("com.medianexus.orchestrator.mapper")
@EnableConfigurationProperties({
        AdultRclonePilotProperties.class,
        AutoBangumiProperties.class,
        AuthProperties.class,
        BangumiProperties.class,
        BooksProperties.class,
        AutoSymlinkProperties.class,
        CloudDrive2Properties.class,
        DatabaseSshTunnelProperties.class,
        EmbyProperties.class,
        OpenListProperties.class,
        PikPakPatProperties.class,
        PanSouProperties.class,
        PikPakPatProperties.class,
        ProwlarrProperties.class,
        QasProperties.class,
        SubtitleUploadProperties.class,
        TelegramWorkerProperties.class,
        TmdbProperties.class,
        UserQuotaProperties.class,
        WeComProperties.class
})
@SpringBootApplication
@EnableScheduling
public class MediaNexusOrchestratorApplication {

    public static void main(String[] args) {
        SpringApplication.run(MediaNexusOrchestratorApplication.class, args);
    }
}
