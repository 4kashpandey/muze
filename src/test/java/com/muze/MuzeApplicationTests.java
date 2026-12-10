package com.muze;

import com.muze.domain.model.User;
import com.muze.domain.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
class MuzeApplicationTests {

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private UserRepository userRepository;

	@Test
	void contextLoads() {
		Integer appliedCount = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" IN ('1', '2') AND \"success\" = TRUE",
				Integer.class
		);
		assertEquals(2, appliedCount, "Flyway V1 and V2 migrations should have executed cleanly");

		User saved = userRepository.save(new User("flyway_user", "flyway@muze.io", "hashedpw"));
		assertNotNull(saved.getId());
		assertTrue(userRepository.findByUsername("flyway_user").isPresent());
		userRepository.delete(saved);
	}

}
