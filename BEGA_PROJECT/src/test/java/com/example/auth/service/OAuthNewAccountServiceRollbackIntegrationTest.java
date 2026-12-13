package com.example.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

import com.example.auth.entity.UserProvider;
import com.example.auth.repository.UserProviderRepository;
import com.example.auth.repository.UserRepository;
import com.example.common.exception.BadRequestBusinessException;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@DataJpaTest
@Import(OAuthNewAccountService.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OAuthNewAccountServiceRollbackIntegrationTest {

    @Autowired
    private OAuthNewAccountService newAccountService;

    @Autowired
    private UserRepository userRepository;

    @MockitoBean
    private UserProviderRepository userProviderRepository;

    @Test
    void providerInsertConflictRollsBackThePreviouslyInsertedUser() {
        String suffix = UUID.randomUUID().toString();
        String providerId = "synthetic-provider-" + suffix;
        String email = "oauth-rollback-" + suffix + "@example.test";
        when(userProviderRepository.findByProviderAndProviderIdForUpdate("google", providerId))
                .thenReturn(Optional.empty());
        doThrow(new DataIntegrityViolationException("synthetic provider identity conflict"))
                .when(userProviderRepository).saveAndFlush(any(UserProvider.class));

        assertThatThrownBy(() -> newAccountService.create(
                email, "Synthetic OAuth", "google", providerId, null))
                .isInstanceOfSatisfying(BadRequestBusinessException.class, exception ->
                        assertThat(exception.getCode()).isEqualTo("OAUTH_ACCOUNT_CONFLICT"));

        assertThat(userRepository.findByEmail(email)).isEmpty();
    }
}
