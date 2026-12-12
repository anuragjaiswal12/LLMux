package dev.llmux.team;

import dev.llmux.api.error.GatewayException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class TeamService {

    private final JdbcClient jdbc;

    public TeamService(JdbcClient jdbc){
        this.jdbc = jdbc;
    }

    public Team create(String name){
        try{
            long id = jdbc.sql("INSERT INTO teams (name) VALUES (:name) RETURNING id")
                    .param("name", name)
                    .query(Long.class)
                    .single();
            return new Team(id, name);
        } catch (DuplicateKeyException ex){
            throw new GatewayException(
                    HttpStatus.CONFLICT,
                    "team_exists",
                    "A team named '" + name + "' already exists"
            );
        }
    }
}
