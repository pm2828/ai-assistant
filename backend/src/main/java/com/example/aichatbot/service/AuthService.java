package com.example.aichatbot.service;

import com.example.aichatbot.dto.AuthResponse;
import com.example.aichatbot.dto.LoginRequest;
import com.example.aichatbot.dto.RegisterRequest;
import com.example.aichatbot.dto.UserResponse;
import com.example.aichatbot.entity.Role;
import com.example.aichatbot.entity.User;
import com.example.aichatbot.exception.DuplicateResourceException;
import com.example.aichatbot.exception.ResourceNotFoundException;
import com.example.aichatbot.mapper.UserMapper;
import com.example.aichatbot.repository.UserRepository;
import com.example.aichatbot.security.AppUserPrincipal;
import com.example.aichatbot.security.JwtService;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;

/**
 * Registration and login use cases.
 */
@Service
public class AuthService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final AuthenticationManager authenticationManager;
    private final JwtService jwtService;
    private final UserMapper userMapper;

    public AuthService(UserRepository userRepository,
                       PasswordEncoder passwordEncoder,
                       AuthenticationManager authenticationManager,
                       JwtService jwtService,
                       UserMapper userMapper) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.authenticationManager = authenticationManager;
        this.jwtService = jwtService;
        this.userMapper = userMapper;
    }

    /**
     * Creates a new account with role {@code USER}. The password is hashed with BCrypt
     * before it reaches the database.
     */
    @Transactional
    public UserResponse register(RegisterRequest request) {
        String username = request.username().trim();
        String email = request.email().trim().toLowerCase(Locale.ROOT);

        if (userRepository.existsByUsername(username)) {
            throw new DuplicateResourceException("Username is already taken");
        }
        if (userRepository.existsByEmail(email)) {
            throw new DuplicateResourceException("Email is already registered");
        }

        User user = new User(username, email, passwordEncoder.encode(request.password()), Role.USER);
        try {
            return userMapper.toResponse(userRepository.saveAndFlush(user));
        } catch (DataIntegrityViolationException ex) {
            // Two concurrent registrations can pass the exists checks; the unique index catches that.
            throw new DuplicateResourceException("Username or email is already registered");
        }
    }

    /**
     * Verifies the credentials through Spring Security's {@code AuthenticationManager}
     * (which uses BCrypt) and returns a signed JWT on success.
     */
    @Transactional(readOnly = true)
    public AuthResponse login(LoginRequest request) {
        Authentication authentication = authenticationManager.authenticate(
                new UsernamePasswordAuthenticationToken(request.usernameOrEmail().trim(), request.password()));

        AppUserPrincipal principal = (AppUserPrincipal) authentication.getPrincipal();
        User user = userRepository.findById(principal.getId())
                .orElseThrow(() -> new UsernameNotFoundException("User no longer exists"));

        String accessToken = jwtService.generateToken(user);
        return new AuthResponse(accessToken, jwtService.expirationSeconds(), userMapper.toResponse(user));
    }

    /** Profile of the currently authenticated user. */
    @Transactional(readOnly = true)
    public UserResponse getCurrentUser(Long userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));
        return userMapper.toResponse(user);
    }
}
