package com.viladevcorp.hosteo.service;

import com.viladevcorp.hosteo.exceptions.*;
import com.viladevcorp.hosteo.model.*;
import com.viladevcorp.hosteo.model.dto.AssignmentOperationError;
import com.viladevcorp.hosteo.model.dto.BulkOperationResult;
import com.viladevcorp.hosteo.model.dto.AssignmentWithNextEventDto;
import com.viladevcorp.hosteo.model.dto.EventDto;
import com.viladevcorp.hosteo.model.forms.AssignmentCreateForm;
import com.viladevcorp.hosteo.model.forms.AssignmentSearchForm;
import com.viladevcorp.hosteo.model.forms.AssignmentUpdateForm;
import com.viladevcorp.hosteo.model.types.AssignmentState;
import com.viladevcorp.hosteo.model.types.EventState;
import com.viladevcorp.hosteo.repository.AssignmentRepository;
import com.viladevcorp.hosteo.repository.EventRepository;
import com.viladevcorp.hosteo.repository.TaskRepository;
import com.viladevcorp.hosteo.utils.AuthUtils;
import com.viladevcorp.hosteo.utils.CodeErrors;
import com.viladevcorp.hosteo.utils.ServiceUtils;

import java.util.*;
import jakarta.persistence.EntityNotFoundException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.expression.spel.ast.Assign;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@Transactional(rollbackFor = Exception.class)
public class AssignmentService {

  private final AssignmentRepository assignmentRepository;
  private final WorkflowService workflowService;
  private final WorkerService workerService;
  private final EventRepository eventRepository;
  private final TaskRepository taskRepository;
  private final AssignmentProcessor assignmentProcessor;
  private final TransactionService transactionService;

  @Autowired
  public AssignmentService(
      AssignmentRepository assignmentRepository,
      WorkflowService workflowService,
      WorkerService workerService,
      EventRepository eventRepository,
      TaskRepository taskRepository,
      AssignmentProcessor assignmentProcessor,
      TransactionService transactionService) {
    this.assignmentRepository = assignmentRepository;
    this.workflowService = workflowService;
    this.workerService = workerService;
    this.eventRepository = eventRepository;
    this.taskRepository = taskRepository;
    this.assignmentProcessor = assignmentProcessor;
    this.transactionService = transactionService;
  }

  public Assignment createAssignment(AssignmentCreateForm form)
      throws EntityNotFoundException,
          DuplicatedEventForTaskException,
          NotAvailableDatesException,
          InvalidDateRangeException,
          CompleteTaskOnNotFinishedEventException,
          ChangeInAssignmentsOfPastEventException,
          AssignChangeLastFinishedEventWhenAnotherEventInProgress,
          AssignmentEndsAfterNextEventStarts,
          AssignmentStartsBeforeEventEnds,
          EntityFrozenException {
    Optional<Task> taskOpt = taskRepository.findById(form.getTaskId(), AuthUtils.getUsername());
    if (taskOpt.isEmpty()) {
      throw new EntityNotFoundException("Task not found with id: " + form.getTaskId());
    }
    Task task = taskOpt.get();

    Optional<Event> eventOpt = eventRepository.findById(form.getEventId(), AuthUtils.getUsername());
    if (eventOpt.isEmpty()) {
      throw new EntityNotFoundException("Event not found with id: " + form.getEventId());
    }
    Event event = eventOpt.get();
    assignmentProcessor.checkWhetherEventAssignmentsCanBeAltered(event);

    Worker worker = workerService.getWorkerById(form.getWorkerId());

    if (!task.isVisible()) {
      throw new EntityFrozenException("Cannot create an assignment for a hidden task.");
    }
    if (task.getApartment() == null || !task.getApartment().isVisible()) {
      throw new EntityFrozenException(
          "Cannot create an assignment for a hidden apartment.");
    }
    if (!worker.isVisible()) {
      throw new EntityFrozenException("Cannot assign a hidden worker.");
    }

    assignmentProcessor.validateAssignment(
        null,
        form.getEventId(),
        form.getStartDate(),
        form.getEndDate(),
        form.getState(),
        task,
        worker);

    Assignment assignment =
        Assignment.builder()
            .task(task)
            .event(event)
            .startDate(form.getStartDate())
            .endDate(form.getEndDate())
            .worker(worker)
            .state(form.getState())
            .build();
    assignment = assignmentRepository.save(assignment);
    event.getAssignments().add(assignment);
    workflowService.calculateApartmentState(task.getApartment().getId());
    transactionService.handleAssignmentChange(assignment, AssignmentState.PENDING, null);
    return assignment;
  }

  public Assignment updateAssignment(AssignmentUpdateForm form)
      throws EntityNotFoundException,
          DuplicatedEventForTaskException,
          NotAvailableDatesException,
          InvalidDateRangeException,
          CompleteTaskOnNotFinishedEventException,
          ChangeInAssignmentsOfPastEventException,
          AssignChangeLastFinishedEventWhenAnotherEventInProgress,
          AssignmentEndsAfterNextEventStarts,
          AssignmentStartsBeforeEventEnds,
          EntityFrozenException {
    Assignment assignment = assignmentProcessor.getAssignmentById(form.getId());
    AssignmentState previousState = assignment.getState();
    Worker previousWorker = assignment.getWorker();

    Event event = assignment.getEvent();
    assignmentProcessor.checkWhetherEventAssignmentsCanBeAltered(event);
    assignmentProcessor.checkAssignmentParentsVisible(assignment);

    Worker worker = workerService.getWorkerById(form.getWorkerId());
    if (!worker.isVisible()) {
      throw new EntityFrozenException("Cannot reassign to a hidden worker.");
    }
    Task task = assignment.getTask();
    assignmentProcessor.validateAssignment(
        assignment.getId(),
        event.getId(),
        form.getStartDate(),
        form.getEndDate(),
        form.getState(),
        task,
        worker);
    BeanUtils.copyProperties(form, assignment, "id");
    assignment.setWorker(worker);
    Assignment result = assignmentRepository.save(assignment);
    workflowService.calculateApartmentState(task.getApartment().getId());
    transactionService.handleAssignmentChange(result, previousState, previousWorker);
    return result;
  }

  public Assignment updateAssignmentState(Assignment assignment, AssignmentState newState)
      throws EntityNotFoundException,
          DuplicatedEventForTaskException,
          NotAvailableDatesException,
          InvalidDateRangeException,
          CompleteTaskOnNotFinishedEventException,
          ChangeInAssignmentsOfPastEventException,
          AssignChangeLastFinishedEventWhenAnotherEventInProgress,
          AssignmentEndsAfterNextEventStarts,
          AssignmentStartsBeforeEventEnds,
          EntityFrozenException {
    assignmentProcessor.checkAssignmentParentsVisible(assignment);
    return assignmentProcessor.executeUpdateAssignmentState(assignment, newState);
  }

  public BulkOperationResult<AssignmentOperationError> updateBulkAssignmentsState(
      Set<UUID> assignmentIds, AssignmentState newState) {

    List<AssignmentOperationError> errors = new ArrayList<>();
    int successCount = 0;

    // Retrieve the assignments from DB
    List<Assignment> assignments = null;
    assignments =
        assignmentRepository.findInIdsAndCreatedByUsername(assignmentIds, AuthUtils.getUsername());

    // Now process the assignments
    for (Assignment assignment : assignments) {
      try {
        // Call the method that starts a new transaction for each assignment.
        assignmentProcessor.executeUpdateAssignmentState(assignment, newState);
        successCount++;
      } catch (EntityNotFoundException e) {
        errors.add(new AssignmentOperationError(assignment, e.getMessage()));
      } catch (DuplicatedEventForTaskException e) {
        errors.add(new AssignmentOperationError(assignment, CodeErrors.DUPLICATED_EVENT_FOR_TASK));
      } catch (NotAvailableDatesException e) {
        errors.add(new AssignmentOperationError(assignment, CodeErrors.NOT_AVAILABLE_DATES));
      } catch (CompleteTaskOnNotFinishedEventException e) {
        errors.add(
            new AssignmentOperationError(assignment, CodeErrors.COMPLETE_TASK_ON_NOT_FINISHED_EVENT));
      } catch (ChangeInAssignmentsOfPastEventException e) {
        errors.add(
            new AssignmentOperationError(assignment, CodeErrors.CHANGE_IN_ASSIGNMENTS_OF_PAST_EVENT));
      } catch (AssignChangeLastFinishedEventWhenAnotherEventInProgress e) {
        errors.add(
            new AssignmentOperationError(
                assignment,
                CodeErrors.ASSIGN_CHANGE_LAST_FINISHED_EVENT_ANOTHER_EVENT_IN_PROGRESS));
      } catch (AssignmentEndsAfterNextEventStarts e) {
        errors.add(
            new AssignmentOperationError(
                assignment, CodeErrors.ASSIGNMENT_ENDS_AFTER_NEXT_EVENT_STARTS));
      } catch (AssignmentStartsBeforeEventEnds e) {
        errors.add(
            new AssignmentOperationError(assignment, CodeErrors.ASSIGNMENT_STARTS_BEFORE_EVENT_ENDS));
      } catch (Exception e) {
        // Catch any other exception to prevent the main loop from stopping.
        errors.add(new AssignmentOperationError(assignment, e.getMessage()));
      }
    }
    return new BulkOperationResult<>(successCount, errors);
  }

  public BulkOperationResult<AssignmentOperationError> deleteBulkAssignments(
      Set<UUID> assignmentIds) {
    List<AssignmentOperationError> errors = new ArrayList<>();
    int successCount = 0;

    List<Assignment> assignments =
        assignmentRepository.findInIdsAndCreatedByUsername(assignmentIds, AuthUtils.getUsername());

    for (Assignment assignment : assignments) {
      try {
        assignmentProcessor.executeDeleteAssignmentLogic(assignment.getId());
        successCount++;
      } catch (ChangeInAssignmentsOfPastEventException e) {
        errors.add(
            new AssignmentOperationError(
                assignment, CodeErrors.CHANGE_IN_ASSIGNMENTS_OF_PAST_EVENT));
      } catch (AssignChangeLastFinishedEventWhenAnotherEventInProgress e) {
        errors.add(
            new AssignmentOperationError(
                assignment,
                CodeErrors.ASSIGN_CHANGE_LAST_FINISHED_EVENT_ANOTHER_EVENT_IN_PROGRESS));
      } catch (Exception e) {
        errors.add(new AssignmentOperationError(assignment, e.getMessage()));
      }
    }
    return new BulkOperationResult<>(successCount, errors);
  }

  public Assignment getAssignmentById(UUID id) throws EntityNotFoundException {
    Optional<Assignment> result = assignmentRepository.findById(id, AuthUtils.getUsername());
    if (result.isEmpty()) {
      throw new EntityNotFoundException("Assignment not found with id: " + id);
    } else {
      return result.get();
    }
  }

  public AssignmentWithNextEventDto getAssignmentByIdWithNextEvent(UUID id)
      throws EntityNotFoundException {
    Optional<Assignment> result = assignmentRepository.findById(id, AuthUtils.getUsername());
    if (result.isEmpty()) {
      throw new EntityNotFoundException("Assignment not found with id: " + id);
    } else {
      Assignment assignment = result.get();
      Event event = assignment.getEvent();
      Event nextEvent =
          eventRepository
              .findFirstEventAfterDateWithState(
                  AuthUtils.getAuthUser().getId(),
                  event.getApartment().getId(),
                  event.getStartDate(),
                  null)
              .orElse(null);
      return new AssignmentWithNextEventDto(
          assignment, nextEvent != null ? new EventDto(nextEvent) : null);
    }
  }

  public List<Assignment> findAssignments(AssignmentSearchForm form) {
    String taskName =
        form.getTaskName() == null || form.getTaskName().isEmpty()
            ? null
            : "%" + form.getTaskName().toLowerCase() + "%";
    PageRequest pageRequest =
        ServiceUtils.createPageRequest(form.getPageNumber(), form.getPageSize());
    return assignmentRepository.advancedSearch(
        AuthUtils.getUsername(), taskName, form.getState(), pageRequest);
  }

  public PageMetadata getAssignmentsMetadata(AssignmentSearchForm form) {
    String taskName =
        form.getTaskName() == null || form.getTaskName().isEmpty()
            ? null
            : "%" + form.getTaskName().toLowerCase() + "%";
    int totalRows =
        assignmentRepository.advancedCount(AuthUtils.getUsername(), taskName, form.getState());
    int totalPages = ServiceUtils.calculateTotalPages(form.getPageSize(), totalRows);
    return new PageMetadata(totalPages, totalRows);
  }

  public void deleteAssignment(UUID id)
      throws EntityNotFoundException,
          ChangeInAssignmentsOfPastEventException,
          AssignChangeLastFinishedEventWhenAnotherEventInProgress,
          EntityFrozenException {
    Assignment assignment = assignmentProcessor.getAssignmentById(id);
    Event event = assignment.getEvent();
    assignmentProcessor.checkWhetherEventAssignmentsCanBeAltered(event);
    assignmentProcessor.checkAssignmentParentsVisible(assignment);
    Apartment apartment = assignment.getTask().getApartment();
    transactionService.deleteDebt(assignment);
    assignmentRepository.delete(assignment);
    event.getAssignments().remove(assignment);
    workflowService.calculateApartmentState(apartment.getId());
  }
}
