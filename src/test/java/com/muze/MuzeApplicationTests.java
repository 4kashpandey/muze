package com.muze;

import com.muze.domain.model.User;
import com.muze.domain.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DataIntegrityViolationException;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
class MuzeApplicationTests {

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private UserRepository userRepository;

	@Test
	void contextLoads() {
		Integer appliedV1 = jdbcTemplate.queryForObject(
				"SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '1' AND \"success\" = TRUE",
				Integer.class
		);
		assertEquals(1, appliedV1, "Flyway V1 migration should have executed cleanly");

		User saved = userRepository.save(new User("flyway_user", "flyway@muze.io", "hashedpw"));
		assertNotNull(saved.getId());
		assertTrue(userRepository.findByUsername("flyway_user").isPresent());
		assertThrows(DataIntegrityViolationException.class, () ->
				userRepository.saveAndFlush(new User("flyway_user", "other@muze.io", "hashedpw"))
		);
		userRepository.delete(saved);
	}
}