package org.example.workersafety_server.repository;

import org.example.workersafety_server.entity.Account;
import org.example.workersafety_server.entity.Role;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;
import java.util.Optional;

public interface AccountRepository extends JpaRepository<Account, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Account a where a.id = :id")
    Optional<Account> findByIdForUpdate(@Param("id") long id);

    Optional<Account> findByAdminLoginIdAndRole(String adminLoginId, Role role);
    Optional<Account> findByAdminLoginId(String adminLoginId);
    boolean existsByRole(Role role);
    boolean existsByRoleAndEnabledTrue(Role role);
    long countByRoleAndEnabledTrue(Role role);
    java.util.List<Account> findAllByRoleInOrderById(java.util.Collection<Role> roles);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Account a where a.role in :roles order by a.id")
    java.util.List<Account> lockAllByRoles(@Param("roles") java.util.Collection<Role> roles);
}
