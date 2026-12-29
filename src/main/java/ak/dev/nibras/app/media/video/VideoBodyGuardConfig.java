package ak.dev.nibras.app.media.video;

import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Registers {@link VideoBodyGuardValve} on the embedded Tomcat. */
@Configuration
public class VideoBodyGuardConfig {

    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> videoBodyGuardCustomizer(VideoProperties props) {
        return factory -> factory.addContextValves(new VideoBodyGuardValve(props));
    }
}
