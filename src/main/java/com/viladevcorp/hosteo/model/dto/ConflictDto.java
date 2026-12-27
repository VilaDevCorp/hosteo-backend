package com.viladevcorp.hosteo.model.dto;

import com.viladevcorp.hosteo.model.types.ConflictType;
import java.util.ArrayList;
import java.util.List;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
public class ConflictDto {

  private String id;
  private ConflictType type;
  private ApartmentDto apartment;

  // Populated when type == NO_SOON_ENOUGH_CLEANING
  private EventDto conflictedEvent;
  private EventDto conflictingEvent;
  private List<AssignmentDto> assignmentsToReschedule = new ArrayList<>();

  // Populated when type == OVERLAPPING
  private List<EventDto> overlappedEvents = new ArrayList<>();
  private List<AssignmentDto> overlappedAssignments = new ArrayList<>();
}
