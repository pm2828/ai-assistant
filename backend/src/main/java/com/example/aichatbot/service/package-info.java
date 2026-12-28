/**
 * Service layer: business logic and transaction boundaries.
 *
 * <p>Services orchestrate repositories, AI clients and mappers. They are the
 * only layer annotated with {@code @Transactional} (e.g. ChatService,
 * AuthService, UserService).
 */
package com.example.aichatbot.service;
