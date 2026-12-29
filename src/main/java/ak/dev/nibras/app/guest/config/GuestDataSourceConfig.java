package ak.dev.nibras.app.guest.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class GuestDataSourceConfig {

    @Bean(destroyMethod = "close")
    public GuestDatabase guestDatabase(GuestProperties props,
                                       @Value("${spring.datasource.url}") String mainUrl,
                                       @Value("${spring.datasource.username:}") String mainUser,
                                       @Value("${spring.datasource.password:}") String mainPassword) {
        return GuestDatabase.create(props, mainUrl, mainUser, mainPassword);
    }
}
