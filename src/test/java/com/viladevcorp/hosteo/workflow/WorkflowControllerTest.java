package com.viladevcorp.hosteo.workflow;

import static com.viladevcorp.hosteo.common.TestConstants.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.viladevcorp.hosteo.common.BaseControllerTest;
import com.viladevcorp.hosteo.common.TestUtils;
import com.viladevcorp.hosteo.model.*;
import com.viladevcorp.hosteo.model.dto.AssignmentDto;
import com.viladevcorp.hosteo.model.dto.ConflictDto;
import com.viladevcorp.hosteo.model.dto.EventSchedulerDto;
import com.viladevcorp.hosteo.model.dto.Job;
import com.viladevcorp.hosteo.model.dto.JobsInfo;
import com.viladevcorp.hosteo.model.dto.WorkerAssignmentDto;
import com.viladevcorp.hosteo.model.types.*;
import com.viladevcorp.hosteo.repository.*;
import com.viladevcorp.hosteo.utils.ApiResponse;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.web.servlet.MockMvc;

class WorkflowControllerTest extends BaseControllerTest {

  @TestConfiguration
  static class FixedClockTestConfig {

    @Bean
    @Primary
    Clock testClock() {
      return Clock.fixed(Instant.parse(NOW), ZoneOffset.UTC);
    }
  }

  @BeforeEach
  void setup() throws Exception {
    testSetupHelper.resetAssignments();
  }

  @Autowired private UserRepository userRepository;

  @Autowired private EventRepository eventRepository;

  @Autowired private TaskRepository taskRepository;

  @Autowired private ApartmentRepository apartmentRepository;

  @Autowired private AssignmentRepository assignmentRepository;

  @Autowired private WorkerRepository workerRepository;

  @Autowired private MockMvc mockMvc;

  @Autowired private ObjectMapper objectMapper;

  private static final String START_OF_WEEK = "01-12-2025";
  private static final String NOW = "2025-12-04T10:00:00Z";

  @Nested
  @DisplayName("Get scheduler info")
  class Scheduler {

    @Test
    void When_GetSchedulerInfo_Ok() throws Exception {
      TestUtils.injectUserSession(ACTIVE_USER_USERNAME_1, userRepository);
      Instant now = Instant.parse(NOW);

      Apartment apartment =
          apartmentRepository.save(
              Apartment.builder()
                  .name("Test Scheduler Apartment")
                  .state(ApartmentState.USED)
                  .build());

      taskRepository.save(
          Task.builder()
              .name("Test Mandatory Task")
              .type(TaskType.MANDATORY)
              .category(CategoryEnum.CLEANING)
              .duration(60)
              .apartment(apartment)
              .steps(new ArrayList<>())
              .build());

      eventRepository.save(
          Event.builder()
              .name("Predecessor Event")
              .apartment(apartment)
              .startDate(now.minusSeconds(10 * 24 * 3600))
              .endDate(now.minusSeconds(8 * 24 * 3600))
              .state(EventState.FINISHED)
              .type(EventType.BOOKING)
              .build());

      // Events inside the scheduler week (01-12-2025 → 08-12-2025)
      Event eventIn1Days =
          eventRepository.save(
              Event.builder()
                  .name("Test Event 1 Day")
                  .apartment(apartment)
                  .startDate(now.plusSeconds(24 * 3600))
                  .endDate(now.plusSeconds(2 * 24 * 3600))
                  .state(EventState.PENDING)
                  .type(EventType.BOOKING)
                  .build());

      Event eventIn3Days =
          eventRepository.save(
              Event.builder()
                  .name("Test Event 3 Days")
                  .apartment(apartment)
                  .startDate(now.plusSeconds(3 * 24 * 3600))
                  .endDate(now.plusSeconds(4 * 24 * 3600))
                  .state(EventState.PENDING)
                  .type(EventType.BOOKING)
                  .build());

      String resultString =
          mockMvc
              .perform(get("/api/scheduler/" + START_OF_WEEK))
              .andExpect(status().isOk())
              .andReturn()
              .getResponse()
              .getContentAsString();

      TypeReference<ApiResponse<SchedulerInfo>> typeReference = new TypeReference<>() {};
      ApiResponse<SchedulerInfo> result = objectMapper.readValue(resultString, typeReference);

      SchedulerInfo info = result.getData();
      assertNotNull(info);
      // The scheduler renders calendar events within the requested week.
      Set<EventSchedulerDto> events = info.getEvents();
      assertTrue(events.stream().anyMatch((event) -> event.getId().equals(eventIn1Days.getId())));
      assertTrue(events.stream().anyMatch((event) -> event.getId().equals(eventIn3Days.getId())));
    }
  }

  @Nested
  @DisplayName("Get jobs")
  class Jobs {

    @Test
    void When_GetJobs_ReturnUnassignedAndUncompletedGroupsOrderedByEndDateAsc() throws Exception {
      TestUtils.injectUserSession(ACTIVE_USER_USERNAME_1, userRepository);
      Instant now = Instant.parse(NOW);

      // Seeded fixtures from resetAssignments() already cover:
      //   - apt1 / ev1 (FINISHED, all tasks FINISHED) -> excluded from both groups
      //   - apt2 / ev2 (IN_PROGRESS, ending 2025-12-05, mandatory task assigned, 3 PENDING
      //     assignments) -> excluded from uncompleted because event is not finished yet
      //   - ev3, ev4, ev5 (PENDING in Jan/Feb 2026) -> beyond 7-day window
      // Reuse apt3 (no seeded tasks/events) and wk1 to add only the remaining edge cases.
      Apartment apartment = testSetupHelper.getTestApartments().get(2);
      Worker worker = testSetupHelper.getTestWorkers().get(0);

      Task mandatoryTask1 =
          taskRepository.save(
              Task.builder()
                  .name("Mandatory Cleaning")
                  .type(TaskType.MANDATORY)
                  .category(CategoryEnum.CLEANING)
                  .duration(60)
                  .apartment(apartment)
                  .steps(new ArrayList<>())
                  .build());

      Task mandatoryTask2 =
          taskRepository.save(
              Task.builder()
                  .name("Mandatory Inspection")
                  .type(TaskType.MANDATORY)
                  .category(CategoryEnum.INSPECTION)
                  .duration(30)
                  .apartment(apartment)
                  .steps(new ArrayList<>())
                  .build());

      Task extraTask =
          taskRepository.save(
              Task.builder()
                  .name("Extra Restock")
                  .type(TaskType.EXTRA)
                  .category(CategoryEnum.OTHER)
                  .duration(15)
                  .apartment(apartment)
                  .steps(new ArrayList<>())
                  .build());

      // Older superseded FINISHED event — should be excluded because a newer FINISHED event exists.
      eventRepository.save(
          Event.builder()
              .name("Superseded Finished Event")
              .apartment(apartment)
              .startDate(now.minusSeconds(20 * 24 * 3600))
              .endDate(now.minusSeconds(18 * 24 * 3600))
              .state(EventState.FINISHED)
              .type(EventType.BOOKING)
              .build());

      // Last FINISHED event: has mandatoryTask1 assigned (PENDING), mandatoryTask2 unassigned,
      // and extraTask assigned (PENDING) -> should appear in BOTH unassigned and uncompleted.
      Event lastFinishedEvent =
          eventRepository.save(
              Event.builder()
                  .name("Finished Event Needing Both")
                  .apartment(apartment)
                  .startDate(now.minusSeconds(5 * 24 * 3600))
                  .endDate(now.minusSeconds(2 * 24 * 3600))
                  .state(EventState.FINISHED)
                  .type(EventType.BOOKING)
                  .build());

      assignmentRepository.save(
          Assignment.builder()
              .event(lastFinishedEvent)
              .task(mandatoryTask1)
              .worker(worker)
              .startDate(now.minusSeconds(24 * 3600))
              .endDate(now.minusSeconds(23 * 3600))
              .state(AssignmentState.PENDING)
              .build());

      assignmentRepository.save(
          Assignment.builder()
              .event(lastFinishedEvent)
              .task(extraTask)
              .worker(worker)
              .startDate(now.minusSeconds(22 * 3600))
              .endDate(now.minusSeconds(21 * 3600))
              .state(AssignmentState.PENDING)
              .build());

      // Upcoming PENDING event ending in 3 days (within 7 days) — has one PENDING assignment and
      // one unassigned mandatory task -> unassigned only (not uncompleted because event is not
      // finished yet).
      Event upcomingWithin7Days =
          eventRepository.save(
              Event.builder()
                  .name("Upcoming Within 7 Days")
                  .apartment(apartment)
                  .startDate(now.plusSeconds(24 * 3600))
                  .endDate(now.plusSeconds(3 * 24 * 3600))
                  .state(EventState.PENDING)
                  .type(EventType.BOOKING)
                  .build());

      assignmentRepository.save(
          Assignment.builder()
              .event(upcomingWithin7Days)
              .task(mandatoryTask1)
              .worker(worker)
              .startDate(now.plusSeconds(4 * 24 * 3600))
              .endDate(now.plusSeconds(4 * 24 * 3600 + 3600))
              .state(AssignmentState.PENDING)
              .build());

      // Event ending in 10 days (beyond 7-day window) — should be excluded, but used as nextEvent.
      Event beyond7Days =
          eventRepository.save(
              Event.builder()
                  .name("Beyond 7 Days")
                  .apartment(apartment)
                  .startDate(now.plusSeconds(8 * 24 * 3600))
                  .endDate(now.plusSeconds(10 * 24 * 3600))
                  .state(EventState.PENDING)
                  .type(EventType.BOOKING)
                  .build());

      String resultString =
          mockMvc
              .perform(get("/api/jobs"))
              .andExpect(status().isOk())
              .andReturn()
              .getResponse()
              .getContentAsString();

      TypeReference<ApiResponse<JobsInfo>> typeReference = new TypeReference<>() {};
      ApiResponse<JobsInfo> result = objectMapper.readValue(resultString, typeReference);

      JobsInfo jobsInfo = result.getData();
      assertNotNull(jobsInfo);

      // Unassigned group: lastFinishedEvent first (2025-12-02), then upcomingWithin7Days
      // (2025-12-07).
      List<Job> unassigned = jobsInfo.getUnassignedJobs();
      assertEquals(2, unassigned.size());
      assertEquals(lastFinishedEvent.getId(), unassigned.get(0).getEvent().getId());
      assertEquals(1, unassigned.get(0).getEvent().getMandatoryUnassignedTasks().size());
      assertEquals(
          mandatoryTask2.getId(),
          unassigned.get(0).getEvent().getMandatoryUnassignedTasks().get(0).getId());
      assertNotNull(unassigned.get(0).getNextEvent());
      assertEquals(upcomingWithin7Days.getId(), unassigned.get(0).getNextEvent().getId());

      assertEquals(upcomingWithin7Days.getId(), unassigned.get(1).getEvent().getId());
      assertEquals(1, unassigned.get(1).getEvent().getMandatoryUnassignedTasks().size());
      assertEquals(
          mandatoryTask2.getId(),
          unassigned.get(1).getEvent().getMandatoryUnassignedTasks().get(0).getId());
      assertNotNull(unassigned.get(1).getNextEvent());
      assertEquals(beyond7Days.getId(), unassigned.get(1).getNextEvent().getId());

      // Uncompleted group: only lastFinishedEvent (2025-12-02). Seeded IN_PROGRESS ev2 and
      // PENDING upcomingWithin7Days are excluded because their events are not finished yet.
      List<Job> uncompleted = jobsInfo.getUncompletedJobs();
      assertEquals(1, uncompleted.size());
      assertEquals(lastFinishedEvent.getId(), uncompleted.get(0).getEvent().getId());
      assertEquals(2, uncompleted.get(0).getEvent().getUncompletedAssignments().size());
      assertNotNull(uncompleted.get(0).getNextEvent());
      assertEquals(upcomingWithin7Days.getId(), uncompleted.get(0).getNextEvent().getId());
    }
  }

  @Nested
  @DisplayName("Get scheduler assignments")
  class SchedulerAssignments {

    @Test
    void When_GetSchedulerAssignments_GroupedByWorkerOrderedByNameAndStartDate() throws Exception {
      TestUtils.injectUserSession(ACTIVE_USER_USERNAME_1, userRepository);

      // resetAssignments() creates, for the test user:
      //   John 1 -> 2025-11-26 10:00, 2025-11-26 14:00, 2026-01-16 16:00
      //   John 2 -> 2025-12-06 12:00, 2025-12-06 16:00
      String resultString =
          mockMvc
              .perform(
                  get("/api/scheduler/assignments")
                      .param("startDate", "01-11-2025")
                      .param("endDate", "31-12-2025"))
              .andExpect(status().isOk())
              .andReturn()
              .getResponse()
              .getContentAsString();

      TypeReference<ApiResponse<List<WorkerAssignmentDto>>> typeReference =
          new TypeReference<>() {};
      ApiResponse<List<WorkerAssignmentDto>> result =
          objectMapper.readValue(resultString, typeReference);

      List<WorkerAssignmentDto> workers = result.getData();
      assertNotNull(workers);
      assertEquals(2, workers.size());

      // Worker groups are ordered alphabetically by name.
      assertEquals(CREATED_WORKER_NAME_1, workers.get(0).getWorker().getName());
      assertEquals(CREATED_WORKER_NAME_2, workers.get(1).getWorker().getName());

      // Assignments are ordered by start date and the out-of-range one is excluded.
      List<AssignmentDto> john1Assignments = workers.get(0).getAssignments();
      assertEquals(2, john1Assignments.size());
      assertTrue(
          john1Assignments.get(0).getStartDate().isBefore(john1Assignments.get(1).getStartDate()));

      List<AssignmentDto> john2Assignments = workers.get(1).getAssignments();
      assertEquals(2, john2Assignments.size());
      assertTrue(
          john2Assignments.get(0).getStartDate().isBefore(john2Assignments.get(1).getStartDate()));

      assertEquals(4, workers.stream().mapToInt(w -> w.getAssignments().size()).sum());
    }

    @Test
    void When_InvalidDates_ReturnBadRequest() throws Exception {
      TestUtils.injectUserSession(ACTIVE_USER_USERNAME_1, userRepository);

      mockMvc
          .perform(
              get("/api/scheduler/assignments")
                  .param("startDate", "not-a-date")
                  .param("endDate", "31-12-2025"))
          .andExpect(status().isBadRequest());

      mockMvc
          .perform(
              get("/api/scheduler/assignments")
                  .param("startDate", "31-12-2025")
                  .param("endDate", "01-11-2025"))
          .andExpect(status().isBadRequest());

      mockMvc
          .perform(get("/api/scheduler/assignments").param("startDate", "01-11-2025"))
          .andExpect(status().isBadRequest());
    }
  }

  @Nested
  @DisplayName("Get conflicts")
  class Conflicts {

    @Test
    void When_GetConflicts_ReturnsOverlappingBeforeCleaningAndRespectsRules() throws Exception {
      TestUtils.injectUserSession(ACTIVE_USER_USERNAME_1, userRepository);

      Worker worker =
          workerRepository.save(
              Worker.builder().name("Conflict Cleaner").language(Language.EN).build());

      // Apartment 1: NO_SOON_ENOUGH_CLEANING (should NOT also emit OVERLAPPING for the late task)
      Apartment aptCleaning =
          apartmentRepository.save(
              Apartment.builder().name("Apt Cleaning").state(ApartmentState.READY).build());
      Task cleaningTask =
          taskRepository.save(
              Task.builder()
                  .name("Deep Clean")
                  .type(TaskType.MANDATORY)
                  .category(CategoryEnum.CLEANING)
                  .duration(60)
                  .apartment(aptCleaning)
                  .steps(new ArrayList<>())
                  .build());

      Event eventA =
          eventRepository.save(
              Event.builder()
                  .name("Guest A")
                  .apartment(aptCleaning)
                  .startDate(Instant.parse("2026-01-04T15:00:00Z"))
                  .endDate(Instant.parse("2026-01-05T11:00:00Z"))
                  .state(EventState.FINISHED)
                  .type(EventType.BOOKING)
                  .source(EventSource.AIRBNB)
                  .build());
      Event eventB =
          eventRepository.save(
              Event.builder()
                  .name("Guest B")
                  .apartment(aptCleaning)
                  .startDate(Instant.parse("2026-01-05T15:00:00Z"))
                  .endDate(Instant.parse("2026-01-08T11:00:00Z"))
                  .state(EventState.PENDING)
                  .type(EventType.BOOKING)
                  .source(EventSource.BOOKING)
                  .build());
      // Scheduled Tuesday 16:00-17:00, which is after Guest B starts (Mon 15:00) AND inside Guest B
      Assignment lateAssignment =
          assignmentRepository.save(
              Assignment.builder()
                  .task(cleaningTask)
                  .event(eventA)
                  .worker(worker)
                  .startDate(Instant.parse("2026-01-06T16:00:00Z"))
                  .endDate(Instant.parse("2026-01-06T17:00:00Z"))
                  .state(AssignmentState.PENDING)
                  .build());

      // Apartment 2: Chain overlap A-B-C where A & C do NOT overlap -> 2 separate cliques {A,B} and
      // {B,C}
      Apartment aptChain =
          apartmentRepository.save(
              Apartment.builder().name("Apt Chain").state(ApartmentState.READY).build());
      Event chainA =
          eventRepository.save(
              Event.builder()
                  .name("Chain A")
                  .apartment(aptChain)
                  .startDate(Instant.parse("2026-02-01T10:00:00Z"))
                  .endDate(Instant.parse("2026-02-03T10:00:00Z"))
                  .state(EventState.PENDING)
                  .type(EventType.BOOKING)
                  .source(EventSource.AIRBNB)
                  .build());
      Event chainB =
          eventRepository.save(
              Event.builder()
                  .name("Chain B")
                  .apartment(aptChain)
                  .startDate(Instant.parse("2026-02-02T10:00:00Z"))
                  .endDate(Instant.parse("2026-02-05T10:00:00Z"))
                  .state(EventState.PENDING)
                  .type(EventType.BOOKING)
                  .source(EventSource.BOOKING)
                  .build());
      Event chainC =
          eventRepository.save(
              Event.builder()
                  .name("Chain C")
                  .apartment(aptChain)
                  .startDate(Instant.parse("2026-02-04T10:00:00Z"))
                  .endDate(Instant.parse("2026-02-06T10:00:00Z"))
                  .state(EventState.PENDING)
                  .type(EventType.BOOKING)
                  .source(EventSource.NONE)
                  .build());

      // Apartment 3: All-finished overlap -> should be ignored
      Apartment aptFinished =
          apartmentRepository.save(
              Apartment.builder().name("Apt Finished").state(ApartmentState.READY).build());
      eventRepository.save(
          Event.builder()
              .name("Past 1")
              .apartment(aptFinished)
              .startDate(Instant.parse("2025-10-01T10:00:00Z"))
              .endDate(Instant.parse("2025-10-03T10:00:00Z"))
              .state(EventState.FINISHED)
              .type(EventType.BOOKING)
              .build());
      eventRepository.save(
          Event.builder()
              .name("Past 2")
              .apartment(aptFinished)
              .startDate(Instant.parse("2025-10-02T10:00:00Z"))
              .endDate(Instant.parse("2025-10-04T10:00:00Z"))
              .state(EventState.FINISHED)
              .type(EventType.BOOKING)
              .build());

      String resultString =
          mockMvc
              .perform(get("/api/conflicts"))
              .andExpect(status().isOk())
              .andReturn()
              .getResponse()
              .getContentAsString();

      TypeReference<ApiResponse<List<ConflictDto>>> typeReference = new TypeReference<>() {};
      List<ConflictDto> conflicts = objectMapper.readValue(resultString, typeReference).getData();

      assertNotNull(conflicts);
      assertEquals(3, conflicts.size());

      // OVERLAPPING conflicts appear first
      assertEquals(ConflictType.OVERLAPPING, conflicts.get(0).getType());
      assertEquals(aptChain.getId(), conflicts.get(0).getApartment().getId());
      assertEquals(
          Set.of(chainA.getId(), chainB.getId()),
          Set.copyOf(
              conflicts.get(0).getOverlappedEvents().stream().map(e -> e.getId()).toList()));

      assertEquals(ConflictType.OVERLAPPING, conflicts.get(1).getType());
      assertEquals(aptChain.getId(), conflicts.get(1).getApartment().getId());
      assertEquals(
          Set.of(chainB.getId(), chainC.getId()),
          Set.copyOf(
              conflicts.get(1).getOverlappedEvents().stream().map(e -> e.getId()).toList()));

      // NO_SOON_ENOUGH_CLEANING appears after OVERLAPPING
      ConflictDto cleaningConflict = conflicts.get(2);
      assertEquals(ConflictType.NO_SOON_ENOUGH_CLEANING, cleaningConflict.getType());
      assertEquals(aptCleaning.getId(), cleaningConflict.getApartment().getId());
      assertEquals(eventA.getId(), cleaningConflict.getConflictedEvent().getId());
      assertEquals(eventB.getId(), cleaningConflict.getConflictingEvent().getId());
      assertEquals(1, cleaningConflict.getAssignmentsToReschedule().size());
      assertEquals(
          lateAssignment.getId(), cleaningConflict.getAssignmentsToReschedule().get(0).getId());
    }
  }
}
