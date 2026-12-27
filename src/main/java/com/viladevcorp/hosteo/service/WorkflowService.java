package com.viladevcorp.hosteo.service;

import com.viladevcorp.hosteo.model.*;
import com.viladevcorp.hosteo.model.dto.*;
import com.viladevcorp.hosteo.model.types.*;
import com.viladevcorp.hosteo.repository.ApartmentRepository;
import com.viladevcorp.hosteo.repository.AssignmentRepository;
import com.viladevcorp.hosteo.repository.EventRepository;
import com.viladevcorp.hosteo.repository.TaskRepository;
import com.viladevcorp.hosteo.utils.AuthUtils;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

import jakarta.persistence.EntityNotFoundException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@Transactional(rollbackFor = Exception.class)
public class WorkflowService {

  private final ApartmentRepository apartmentRepository;
  private final EventRepository eventRepository;
  private final AssignmentRepository assignmentRepository;
  private final Clock clock;

  @Autowired
  public WorkflowService(
      ApartmentRepository apartmentRepository,
      EventRepository eventRepository,
      AssignmentRepository assignmentRepository,
      TaskRepository taskRepository,
      Clock clock) {
    this.apartmentRepository = apartmentRepository;
    this.eventRepository = eventRepository;
    this.assignmentRepository = assignmentRepository;
    this.clock = clock;
  }

  public void calculateApartmentState(UUID id) throws EntityNotFoundException {

    Optional<Apartment> apartmentOpt = apartmentRepository.findById(id, AuthUtils.getUsername());
    if (apartmentOpt.isEmpty()) {
      throw new EntityNotFoundException("Apartment not found with id: " + id);
    }
    Apartment apartment = apartmentOpt.get();

    // A hidden apartment is frozen history: its state is no longer recomputed.
    if (!apartment.isVisible()) {
      return;
    }

    // If the apartment has an event in progress, is occupied
    if (eventRepository.existsEventByApartmentIdAndState(id, EventState.IN_PROGRESS)) {
      apartment.setState(ApartmentState.OCCUPIED);
      apartmentRepository.save(apartment);
      return;
    }

    List<Task> apartmentTasks = apartment.getTasks().stream().filter(Task::isVisible).toList();
    // If the apartment has no tasks, its ready (nothing to do)
    if (apartmentTasks.isEmpty()) {
      apartment.setState(ApartmentState.READY);
      apartmentRepository.save(apartment);
      return;
    }

    // We index by taskId the tasks (faster access)
    Map<UUID, Task> mandatoryTasksMap = new HashMap<>();
    apartmentTasks.forEach(
        task -> {
          if (task.getType() == TaskType.MANDATORY) {
            mandatoryTasksMap.put(task.getId(), task);
          }
        });

    // Get the last finished event of the apartment
    Optional<Event> lastFinishedEvent =
        eventRepository.findFirstByCreatedByUsernameAndApartmentIdAndStateOrderByEndDateDesc(
            AuthUtils.getUsername(), id, EventState.FINISHED);

    // If not finished event found, the apartment is ready
    if (lastFinishedEvent.isEmpty()) {
      apartment.setState(ApartmentState.READY);
      apartmentRepository.save(apartment);
      return;
    }

    // We loop through the assignments of that last finished event
    Set<Assignment> eventAssignments = lastFinishedEvent.get().getAssignments();
    for (Assignment assignment : eventAssignments) {
      if (!assignment.getTask().isVisible()) {
        continue;
      }
      // If one of the assignments is not completed, the apartment is still USED (if
      // the not
      // completed is an optional task, we still have to set used, as optional tasks
      // are mandatory
      // when scheduled)
      if (assignment.getState().isPending()) {
        apartment.setState(ApartmentState.USED);
        apartmentRepository.save(apartment);
        return;
      }
      // If the finished task is one of the mandatory, we remove it from the map
      if (assignment.getTask().getType() == TaskType.MANDATORY) {
        mandatoryTasksMap.remove(assignment.getTask().getId());
      }
    }

    // At the end, if the map is empty (all mandatory tasks completed) we can set to
    // ready the apartment
    if (mandatoryTasksMap.isEmpty()) {
      apartment.setState(ApartmentState.READY);
    } else {
      apartment.setState(ApartmentState.USED);
    }
    apartmentRepository.save(apartment);
  }

  private List<TaskDto> getMandatoryTasks(
      Apartment apartment, Map<UUID, List<TaskDto>> mandatoryTasksByApartment) {
    return mandatoryTasksByApartment.computeIfAbsent(
        apartment.getId(),
        ignored ->
            apartment.getTasks().stream()
                .filter(task -> task.isVisible() && task.getType() == TaskType.MANDATORY)
                .map(TaskDto::new)
                .collect(Collectors.toList()));
  }

  /**
   * Processes an event for the scheduler: computes task/assignment counts and stores them in the
   * event DTO. Does NOT fetch the previous event — that relationship is handled externally via the
   * {@code previousEvent} map in {@link SchedulerInfo}.
   */
  private EventSchedulerDto processEventForScheduler(
      Event event,
      Map<UUID, List<TaskDto>> mandatoryTasksByApartment,
      Map<UUID, EventSchedulerDto> eventMap)
      throws EntityNotFoundException {
    if (event == null) {
      return null;
    }
    // If the event has already been processed, we return the cached info
    if (eventMap != null && eventMap.containsKey(event.getId())) {
      return eventMap.get(event.getId());
    }

    List<TaskDto> apartmentMandatoryTasks =
        getMandatoryTasks(event.getApartment(), mandatoryTasksByApartment);
    // We create the eventDto based on the event
    EventSchedulerDto eventDto = new EventSchedulerDto(event);

    // We get the assignments of the event
    Set<Assignment> eventAssignments = event.getAssignments();
    int nMandatoryAssignedTask = 0, nExtraAssignedTask = 0, nCompletedAssignments = 0;
    List<AssignmentDto> uncompletedAssignments = new ArrayList<>();

    List<TaskDto> mandatoryUnassignedTasks = new ArrayList<>(apartmentMandatoryTasks);

    // For each assignment of the event
    for (Assignment assignment : eventAssignments) {
      // Completed assignments for invisible tasks are not counted in
      // nCompletedAssignments
      if (!assignment.getTask().isVisible()) {
        continue;
      }
      // If its mandatory task, we add it to the mandatory assigned tasks counter
      if (assignment.getTask().getType() == TaskType.MANDATORY) {
        nMandatoryAssignedTask++;
        // We remove the task of the assignment from the list of mandatory unassigned
        // tasks
        mandatoryUnassignedTasks.removeIf(
            taskDto -> taskDto.getId().equals(assignment.getTask().getId()));
      } else {
        // If its extra, we add it to the extra assigned tasks counter
        nExtraAssignedTask++;
      }
      // If the assignment is finished, we add it to the completed assignments counter
      if (assignment.getState() == AssignmentState.FINISHED) {
        nCompletedAssignments++;
      } else {
        // If its not finished, we add it to the uncompleted assignments list
        uncompletedAssignments.add(new AssignmentDto(assignment));
      }
    }
    eventDto.setNMandatoryAssignedTasks(nMandatoryAssignedTask);
    eventDto.setNExtraAssignedTasks(nExtraAssignedTask);
    eventDto.setMandatoryUnassignedTasks(mandatoryUnassignedTasks);
    eventDto.setNCompletedAssignments(nCompletedAssignments);
    eventDto.setUncompletedAssignments(uncompletedAssignments);

    if (eventMap != null) {
      eventMap.put(event.getId(), eventDto);
    }
    return eventDto;
  }

  public SchedulerInfo getSchedulerInfo(Instant startDate, Instant endDate)
      throws EntityNotFoundException {
    SchedulerInfo schedulerInfo = new SchedulerInfo();

    // Events happening in the range of the scheduler range
    List<Event> eventsOnRange =
        eventRepository.findEventsByDateRange(AuthUtils.getUsername(), startDate, endDate);

    // Cached mandatory tasks by apartment
    Map<UUID, List<TaskDto>> mandatoryTasksByApartment = new HashMap<>();
    Set<EventSchedulerDto> processedEvents = new HashSet<>();
    // Process events on range to get scheduler info — store IDs only
    for (Event event : eventsOnRange) {
      processedEvents.add(processEventForScheduler(event, mandatoryTasksByApartment, null));
    }
    schedulerInfo.setEvents(processedEvents);
    // Map assignments in range to DTOs (event is already JOIN FETCHed)
    schedulerInfo.setAssignments(
        assignmentRepository
            .findByApartmentAndStateAndDateRange(
                AuthUtils.getUsername(), null, null, startDate, endDate)
            .stream()
            .map(AssignmentDto::new)
            .collect(Collectors.toSet()));
    return schedulerInfo;
  }

  /**
   * Returns the assignments starting within the given range, grouped by worker. Workers are ordered
   * alphabetically by name and each worker's assignments are ordered by start date ascending.
   */
  public List<WorkerAssignmentDto> getAssignmentsByWorker(Instant startDate, Instant endDate) {
    List<Assignment> assignments =
        assignmentRepository.findSchedulerAssignments(AuthUtils.getUsername(), startDate, endDate);

    Map<UUID, Worker> workersById = new LinkedHashMap<>();
    Map<UUID, List<AssignmentDto>> assignmentsByWorker = new LinkedHashMap<>();

    for (Assignment assignment : assignments) {
      Worker worker = assignment.getWorker();
      workersById.putIfAbsent(worker.getId(), worker);
      assignmentsByWorker
          .computeIfAbsent(worker.getId(), ignored -> new ArrayList<>())
          .add(new AssignmentDto(assignment));
    }

    return assignmentsByWorker.entrySet().stream()
        .map(
            entry -> {
              List<AssignmentDto> workerAssignments = entry.getValue();
              return new WorkerAssignmentDto(workersById.get(entry.getKey()), workerAssignments);
            })
        .toList();
  }

  /**
   * Computes pending jobs for all non-frozen events ending on or before now + 7 days:
   *
   * <ul>
   *   <li>{@code unassignedJobs}: events that have mandatory tasks still unassigned.
   *   <li>{@code uncompletedJobs}: finished events that have assigned tasks (mandatory or extra)
   *       not yet completed.
   * </ul>
   *
   * <p>Finished events that have already been superseded by a newer finished or in-progress event
   * are excluded because their assignments are immutable. Non-finished events are excluded from
   * {@code uncompletedJobs} because assignments cannot be completed until their event is finished.
   * Both lists are ordered by event endDate ascending.
   */
  public JobsInfo getJobs() {
    List<Job> unassignedJobs = new ArrayList<>();
    List<Job> uncompletedJobs = new ArrayList<>();

    String username = AuthUtils.getUsername();
    UUID userId = AuthUtils.getAuthUser().getId();
    Instant limit = Instant.now(clock).plusSeconds(7L * 24 * 3600);

    List<Event> candidateEvents = eventRepository.findNonFrozenEventsEndingBefore(username, limit);

    Map<UUID, List<TaskDto>> mandatoryTasksByApartment = new HashMap<>();
    Map<UUID, EventSchedulerDto> eventMap = new HashMap<>();
    Map<UUID, Optional<UUID>> lastFinishedEventIdByApartment = new HashMap<>();
    Map<UUID, Boolean> hasInProgressByApartment = new HashMap<>();

    for (Event event : candidateEvents) {
      UUID apartmentId = event.getApartment().getId();

      // Skip the finished events if they are not the last one (we also skip the last
      // one if there
      // is a in progress event, as we cannot modify it)
      if (event.getState().isFinished()) {
        Optional<UUID> lastFinishedId =
            lastFinishedEventIdByApartment.computeIfAbsent(
                apartmentId,
                id ->
                    eventRepository
                        .findFirstByCreatedByUsernameAndApartmentIdAndStateOrderByEndDateDesc(
                            username, id, EventState.FINISHED)
                        .map(Event::getId));
        boolean hasInProgress =
            hasInProgressByApartment.computeIfAbsent(
                apartmentId,
                id -> eventRepository.existsEventByApartmentIdAndState(id, EventState.IN_PROGRESS));
        if (!lastFinishedId.map(event.getId()::equals).orElse(false) || hasInProgress) {
          continue;
        }
      }

      EventSchedulerDto eventDto =
          processEventForScheduler(event, mandatoryTasksByApartment, eventMap);

      boolean hasUnassigned = !eventDto.getMandatoryUnassignedTasks().isEmpty();
      // If the event is not completed, we dont count the uncompleted (we cannot
      // complete them)
      boolean hasUncompleted = event.getState().isFinished() && hasUnfinishedTasks(eventDto);

      if (!hasUnassigned && !hasUncompleted) {
        continue;
      }

      EventDto nextEventDto =
          eventRepository
              .findFirstEventAfterDateWithState(userId, apartmentId, event.getStartDate(), null)
              .map(EventDto::new)
              .orElse(null);

      Job job = new Job(eventDto, nextEventDto);

      if (hasUnassigned) {
        unassignedJobs.add(job);
      }
      if (hasUncompleted) {
        uncompletedJobs.add(job);
      }
    }

    Comparator<Job> byEndDateAsc = Comparator.comparing(item -> item.getEvent().getEndDate());
    unassignedJobs.sort(byEndDateAsc);
    uncompletedJobs.sort(byEndDateAsc);

    JobsInfo jobsInfo = new JobsInfo();
    jobsInfo.setUnassignedJobs(unassignedJobs);
    jobsInfo.setUncompletedJobs(uncompletedJobs);
    return jobsInfo;
  }

  /** Checks whether the event scheduler DTO has any unfinished (pending) assignments. */
  private boolean hasUnfinishedTasks(EventSchedulerDto dto) {
    return dto.getUncompletedAssignments() != null && !dto.getUncompletedAssignments().isEmpty();
  }

  private record ScheduleInterval(
      UUID id,
      boolean isEvent,
      Instant startDate,
      Instant endDate,
      boolean finished,
      Event event,
      Assignment assignment) {}

  private record TimelinePoint(Instant time, boolean isStart, ScheduleInterval item) {}

  /**
   * Computes all active scheduling conflicts across visible apartments for the authenticated user:
   *
   * <ul>
   *   <li>{@link ConflictType#OVERLAPPING}: groups of events and/or assignments on the same
   *       apartment that all overlap each other at the same time (excluding groups where every item
   *       is finished, and excluding pending assignments already reported as {@code
   *       NO_SOON_ENOUGH_CLEANING}).
   *   <li>{@link ConflictType#NO_SOON_ENOUGH_CLEANING}: consecutive non-overlapping events where
   *       the upcoming event is {@code PENDING} and the earlier event has {@code PENDING}
   *       assignments ending after the upcoming event starts.
   * </ul>
   *
   * <p>{@code OVERLAPPING} conflicts appear first, followed by {@code NO_SOON_ENOUGH_CLEANING}.
   */
  public List<ConflictDto> getConflicts() {
    String username = AuthUtils.getUsername();

    Instant minEventStart = eventRepository.findMinActiveStartDate(username);
    Instant minAssignmentStart = assignmentRepository.findMinPendingStartDate(username);
    Instant minActiveStart = earliestInstant(minEventStart, minAssignmentStart);
    if (minActiveStart == null) {
      return Collections.emptyList();
    }

    List<Event> allEvents = eventRepository.findConflictCandidateEvents(username, minActiveStart);
    List<Assignment> allAssignments =
        assignmentRepository.findConflictCandidateAssignments(username, minActiveStart);

    // We create the maps for faster lookup of the elements
    Map<UUID, Apartment> apartmentsById = new LinkedHashMap<>();
    Map<UUID, List<Event>> eventsByApartment = new HashMap<>();
    Map<UUID, List<Assignment>> assignmentsByApartment = new HashMap<>();
    Map<UUID, List<Assignment>> assignmentsByEventId = new HashMap<>();

    for (Event event : allEvents) {
      Apartment apartment = event.getApartment();
      if (apartment == null) {
        continue;
      }
      apartmentsById.putIfAbsent(apartment.getId(), apartment);
      eventsByApartment.computeIfAbsent(apartment.getId(), ignored -> new ArrayList<>()).add(event);
    }

    for (Assignment assignment : allAssignments) {
      Apartment apartment =
          assignment.getTask() != null ? assignment.getTask().getApartment() : null;
      if (apartment == null) {
        continue;
      }
      apartmentsById.putIfAbsent(apartment.getId(), apartment);
      assignmentsByApartment
          .computeIfAbsent(apartment.getId(), ignored -> new ArrayList<>())
          .add(assignment);
      if (assignment.getEvent() != null) {
        assignmentsByEventId
            .computeIfAbsent(assignment.getEvent().getId(), ignored -> new ArrayList<>())
            .add(assignment);
      }
    }

    List<ConflictDto> overlappingConflicts = new ArrayList<>();
    List<ConflictDto> cleaningConflicts = new ArrayList<>();

    for (Map.Entry<UUID, Apartment> entry : apartmentsById.entrySet()) {
      UUID apartmentId = entry.getKey();
      Apartment apartment = entry.getValue();
      ApartmentDto apartmentDto = new ApartmentDto(apartment);

      List<Event> apartmentEvents =
          eventsByApartment.getOrDefault(apartmentId, Collections.emptyList());
      List<Assignment> apartmentAssignments =
          assignmentsByApartment.getOrDefault(apartmentId, Collections.emptyList());

      // 1. Detect NO_SOON_ENOUGH_CLEANING conflicts first so we avoid
      // double-reporting their
      // late pending assignments as OVERLAPPING conflicts.
      Set<UUID> rescheduleAssignmentIds = new HashSet<>();

      for (int i = 0; i < apartmentEvents.size(); i++) {
        Event conflictedEvent = apartmentEvents.get(i);

        // Find the earliest subsequent event with a strictly positive gap after
        // conflictedEvent
        Event conflictingEvent = null;
        for (int j = i + 1; j < apartmentEvents.size(); j++) {
          Event candidate = apartmentEvents.get(j);
          if (candidate.getStartDate().isAfter(conflictedEvent.getEndDate())) {
            conflictingEvent = candidate;
            break;
          }
        }

        if (conflictingEvent == null || !conflictingEvent.getState().isPending()) {
          continue;
        }

        Instant nextStart = conflictingEvent.getStartDate();
        List<Assignment> lateAssignments =
            assignmentsByEventId
                .getOrDefault(conflictedEvent.getId(), Collections.emptyList())
                .stream()
                .filter(a -> a.getState().isPending() && a.getEndDate().isAfter(nextStart))
                .toList();

        if (!lateAssignments.isEmpty()) {
          ConflictDto conflict = new ConflictDto();
          String rawKey =
              ConflictType.NO_SOON_ENOUGH_CLEANING.name()
                  + ":"
                  + apartmentId
                  + ":"
                  + conflictedEvent.getId()
                  + ":"
                  + conflictingEvent.getId();
          conflict.setId(
              UUID.nameUUIDFromBytes(rawKey.getBytes(StandardCharsets.UTF_8)).toString());
          conflict.setType(ConflictType.NO_SOON_ENOUGH_CLEANING);
          conflict.setApartment(apartmentDto);
          conflict.setConflictedEvent(new EventDto(conflictedEvent));
          conflict.setConflictingEvent(new EventDto(conflictingEvent));
          conflict.setAssignmentsToReschedule(
              lateAssignments.stream().map(AssignmentDto::new).toList());
          cleaningConflicts.add(conflict);

          for (Assignment late : lateAssignments) {
            rescheduleAssignmentIds.add(late.getId());
          }
        }
      }

      // 2. Detect OVERLAPPING conflicts by walking the timeline and snapshotting each
      // group of
      // items that are simultaneously active.
      List<ScheduleInterval> intervals = new ArrayList<>();
      for (Event event : apartmentEvents) {
        intervals.add(
            new ScheduleInterval(
                event.getId(),
                true,
                event.getStartDate(),
                event.getEndDate(),
                event.getState().isFinished(),
                event,
                null));
      }
      for (Assignment assignment : apartmentAssignments) {
        if (rescheduleAssignmentIds.contains(assignment.getId())) {
          continue;
        }
        intervals.add(
            new ScheduleInterval(
                assignment.getId(),
                false,
                assignment.getStartDate(),
                assignment.getEndDate(),
                assignment.getState().isFinished(),
                null,
                assignment));
      }

      List<List<ScheduleInterval>> overlapGroups = findOverlappingGroups(intervals);
      for (List<ScheduleInterval> overlapGroup : overlapGroups) {
        // Ignore the overlap group if all items are finished (history, we dont care)
        if (overlapGroup.stream().allMatch(ScheduleInterval::finished)) {
          continue;
        }

        List<EventDto> overlappedEvents =
            overlapGroup.stream()
                .filter(ScheduleInterval::isEvent)
                .map(ScheduleInterval::event)
                .map(EventDto::new)
                .toList();

        List<AssignmentDto> overlappedAssignments =
            overlapGroup.stream()
                .filter(item -> !item.isEvent())
                .map(ScheduleInterval::assignment)
                .map(AssignmentDto::new)
                .toList();

        String rawKey =
            ConflictType.OVERLAPPING.name()
                + ":"
                + apartmentId
                + ":"
                + overlapGroup.stream()
                    .map(item -> (item.isEvent() ? "E:" : "A:") + item.id())
                    .collect(Collectors.joining(","));

        ConflictDto conflict = new ConflictDto();
        conflict.setId(UUID.nameUUIDFromBytes(rawKey.getBytes(StandardCharsets.UTF_8)).toString());
        conflict.setType(ConflictType.OVERLAPPING);
        conflict.setApartment(apartmentDto);
        conflict.setOverlappedEvents(overlappedEvents);
        conflict.setOverlappedAssignments(overlappedAssignments);
        overlappingConflicts.add(conflict);
      }
    }

    overlappingConflicts.sort(
        Comparator.comparing(this::earliestConflictStart)
            .thenComparing(
                c ->
                    c.getApartment() != null && c.getApartment().getName() != null
                        ? c.getApartment().getName()
                        : ""));

    cleaningConflicts.sort(
        Comparator.comparing((ConflictDto c) -> c.getConflictingEvent().getStartDate())
            .thenComparing(
                c ->
                    c.getApartment() != null && c.getApartment().getName() != null
                        ? c.getApartment().getName()
                        : ""));

    List<ConflictDto> result =
        new ArrayList<>(overlappingConflicts.size() + cleaningConflicts.size());
    result.addAll(overlappingConflicts);
    result.addAll(cleaningConflicts);
    return result;
  }

  private Instant earliestInstant(Instant a, Instant b) {
    if (a == null) {
      return b;
    }
    if (b == null) {
      return a;
    }
    return a.isBefore(b) ? a : b;
  }

  private Instant earliestConflictStart(ConflictDto conflict) {
    Instant earliest = Instant.MAX;
    if (conflict.getOverlappedEvents() != null) {
      for (EventDto e : conflict.getOverlappedEvents()) {
        if (e.getStartDate() != null && e.getStartDate().isBefore(earliest)) {
          earliest = e.getStartDate();
        }
      }
    }
    if (conflict.getOverlappedAssignments() != null) {
      for (AssignmentDto a : conflict.getOverlappedAssignments()) {
        if (a.getStartDate() != null && a.getStartDate().isBefore(earliest)) {
          earliest = a.getStartDate();
        }
      }
    }
    return earliest;
  }

  /**
   * Walks all interval start (true) and end (false) points in chronological order. Whenever the
   * active set reaches a peak (one or more items just started, and now an item is ending while 2+
   * items are active), snapshots that active set as a group of mutually overlapping items.
   */
  private List<List<ScheduleInterval>> findOverlappingGroups(List<ScheduleInterval> intervals) {
    if (intervals.size() < 2) {
      return Collections.emptyList();
    }

    List<TimelinePoint> points = new ArrayList<>(intervals.size() * 2);
    for (ScheduleInterval item : intervals) {
      if (item.startDate() == null || item.endDate() == null) {
        continue;
      }
      points.add(new TimelinePoint(item.startDate(), true, item));
      points.add(new TimelinePoint(item.endDate(), false, item));
    }

    // At the same timestamp, process ends (false) before starts (true) so back-to-back
    // intervals like [10:00, 11:00) and [11:00, 12:00) do not count as overlapping.
    points.sort(Comparator.comparing(TimelinePoint::time).thenComparing(TimelinePoint::isStart));

    List<List<ScheduleInterval>> overlapGroups = new ArrayList<>();
    Set<ScheduleInterval> active = new LinkedHashSet<>();
    boolean addedSinceLastRemoval = false;

    int i = 0;
    while (i < points.size()) {
      Instant currentTime = points.get(i).time();
      List<ScheduleInterval> removals = new ArrayList<>();
      List<ScheduleInterval> additions = new ArrayList<>();

      while (i < points.size() && points.get(i).time().equals(currentTime)) {
        TimelinePoint p = points.get(i);
        if (!p.isStart()) {
          removals.add(p.item());
        } else {
          additions.add(p.item());
        }
        i++;
      }

      if (!removals.isEmpty()) {
        if (addedSinceLastRemoval && active.size() >= 2) {
          overlapGroups.add(new ArrayList<>(active));
        }
        active.removeAll(removals);
        addedSinceLastRemoval = false;
      }

      if (!additions.isEmpty()) {
        active.addAll(additions);
        addedSinceLastRemoval = true;
      }
    }

    return overlapGroups;
  }
}
