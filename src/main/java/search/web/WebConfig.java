package search.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import search.db.DatabaseManager;
import search.db.SearchHistoryRepository;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;

@Configuration
class WebConfig {
    @Bean
    SearchHistoryRepository searchHistoryRepository(@Value("${search.database}") String databaseFile)
            throws IOException, SQLException {
        return new SearchHistoryRepository(new DatabaseManager(Path.of(databaseFile)));
    }
}
