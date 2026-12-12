-- Initial user accounts table matching com.muze.domain.model.User
CREATE TABLE IF NOT EXISTS users (
                                     id UUID NOT NULL,
                                     username VARCHAR(50) NOT NULL,
    email VARCHAR(100) NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    role VARCHAR(20) NOT NULL DEFAULT 'ROLE_USER',
    created_at TIMESTAMP(6) WITH TIME ZONE NOT NULL,
                                updated_at TIMESTAMP(6) WITH TIME ZONE NOT NULL,
                                CONSTRAINT pk_users PRIMARY KEY (id)
    );

CREATE UNIQUE INDEX IF NOT EXISTS idx_users_username ON users (username);
CREATE UNIQUE INDEX IF NOT EXISTS idx_users_email ON users (email);