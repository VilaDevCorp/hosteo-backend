package com.viladevcorp.hosteo.repository;

import com.viladevcorp.hosteo.model.Assignment;
import com.viladevcorp.hosteo.model.types.AssignmentState;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Repository
public interface AssignmentRepository extends EntityRepository<Assignment> {

  @Query(
      "SELECT a FROM Assignment a WHERE a.createdBy.username = :username "
          + "AND (:taskName IS NULL OR LOWER(a.task.name) LIKE :taskName) "
          + "AND (:state IS NULL OR a.state = :state) "
          + "ORDER BY a.startDate DESC")
  List<Assignment> advancedSearch(
      @Param("username") String username,
      @Param("taskName") String taskName,
      @Param("state") String state,
      Pageable pageable);

  @Query(
      "SELECT COUNT(a) FROM Assignment a WHERE a.createdBy.username = :username "
          + "AND (:taskName IS NULL OR LOWER(a.task.name) LIKE :taskName) "
          + "AND (:state IS NULL OR a.state = :state)")
  int advancedCount(
      @Param("username") String username,
      @Param("taskName") String taskName,
      @Param("state") String state);

  @Query(
      "SELECT a FROM Assignment a WHERE a.task.id = :taskId AND a.createdBy.username = :username")
  Set<Assignment> findByTaskIdAndCreatedByUsername(UUID taskId, String username);

  @Query(
      value =
          "SELECT a FROM Assignment a "
              + "WHERE a.createdBy.username = :username "
              + "AND a.task.apartment.id = :apartmentId "
              + "AND a.startDate < :endDate "
              + "AND a.endDate > :startDate "
              + "AND (:excludeAssignmentId IS NULL OR a.id != :excludeAssignmentId) ")
  List<Assignment> findAssignmentsBetween(
      String username,
      UUID apartmentId,
      Instant startDate,
      Instant endDate,
      UUID excludeAssignmentId);

  @Query(
      value =
          "SELECT CASE WHEN COUNT(a) > 0 THEN true ELSE false END FROM Assignment a "
              + "WHERE a.createdBy.username = :username "
              + "AND a.worker.id = :workerId "
              + "AND a.startDate < :endDate "
              + "AND a.endDate > :startDate "
              + "AND (:excludeAssignmentId IS NULL OR a.id != :excludeAssignmentId) ")
  boolean checkWorkerAvailability(
      String username, UUID workerId, Instant startDate, Instant endDate, UUID excludeAssignmentId);

  @Query(
      "SELECT a FROM Assignment a "
          + "LEFT JOIN FETCH a.event "
          + "WHERE a.createdBy.username = :username "
          + "AND (:apartmentId IS NULL OR a.task.apartment.id = :apartmentId) "
          + "AND (:state IS NULL OR a.state = :state) AND (CAST(:startDate AS TIMESTAMP) IS NULL OR a.startDate >= :startDate) "
          + "AND (CAST(:endDate AS TIMESTAMP) IS NULL OR a.startDate < :endDate)")
  Set<Assignment> findByApartmentAndStateAndDateRange(
      String username, UUID apartmentId, String state, Instant startDate, Instant endDate);

  @Query(
      "SELECT a FROM Assignment a "
          + "JOIN FETCH a.worker w "
          + "JOIN FETCH a.task t "
          + "LEFT JOIN FETCH t.apartment "
          + "LEFT JOIN FETCH a.event "
          + "WHERE a.createdBy.username = :username "
          + "AND a.startDate >= :startDate "
          + "AND a.startDate < :endDate "
          + "ORDER BY w.name ASC, a.startDate ASC")
  List<Assignment> findSchedulerAssignments(
      @Param("username") String username,
      @Param("startDate") Instant startDate,
      @Param("endDate") Instant endDate);

  @Query(
      "SELECT MIN(a.startDate) FROM Assignment a "
          + "WHERE a.createdBy.username = :username "
          + "AND a.task.apartment.visible = true "
          + "AND a.task.visible = true "
          + "AND a.state = com.viladevcorp.hosteo.model.types.AssignmentState.PENDING")
  Instant findMinPendingStartDate(@Param("username") String username);

  @Query(
      "SELECT a FROM Assignment a "
          + "JOIN FETCH a.worker w "
          + "JOIN FETCH a.task t "
          + "JOIN FETCH t.apartment ap "
          + "LEFT JOIN FETCH a.event e "
          + "WHERE a.createdBy.username = :username "
          + "AND ap.visible = true "
          + "AND t.visible = true "
          + "AND (a.state = com.viladevcorp.hosteo.model.types.AssignmentState.PENDING "
          + "  OR a.endDate > :minActiveStart) "
          + "ORDER BY ap.id ASC, a.startDate ASC, a.endDate ASC, a.id ASC")
  List<Assignment> findConflictCandidateAssignments(
      @Param("username") String username, @Param("minActiveStart") Instant minActiveStart);

  @Query(
      "SELECT a FROM Assignment a WHERE a.createdBy.username = :username  "
          + "AND a.id IN :ids ORDER BY a.startDate ASC ")
  List<Assignment> findInIdsAndCreatedByUsername(Set<UUID> ids, String username);

  boolean existsByTaskIdAndCreatedByUsername(UUID taskId, String username);

  boolean existsByWorkerIdAndCreatedByUsername(UUID workerId, String username);

  boolean existsByTaskIdAndStateAndCreatedByUsername(
      UUID taskId, AssignmentState state, String username);

  boolean existsByWorkerIdAndStateAndCreatedByUsername(
      UUID workerId, AssignmentState state, String username);

  boolean existsByTaskApartmentIdAndStateAndCreatedByUsername(
      UUID apartmentId, AssignmentState state, String username);

  @Modifying
  @Query(
      "DELETE FROM Assignment a WHERE a.task.apartment.id = :apartmentId "
          + "AND a.createdBy.username = :username")
  void deleteByApartmentId(@Param("apartmentId") UUID apartmentId, @Param("username") String username);
}
