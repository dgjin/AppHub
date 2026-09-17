package dev.apphub.core.identity;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;

public interface UserRepository extends JpaRepository<AppUser, Long> {
    Optional<AppUser> findByUsernameIgnoreCase(String username);

    long countByGlobalRoleAndEnabledTrue(String globalRole);

    /**
     * Acquire these locks before reading or modifying an administrator, in the same
     * transaction. All administrator disable/demotion paths must use this protocol;
     * a count query alone cannot protect the last enabled administrator.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from AppUser u where u.globalRole = 'ADMIN' and u.enabled = true order by u.id")
    List<AppUser> findEnabledAdministratorsForUpdate();
}
