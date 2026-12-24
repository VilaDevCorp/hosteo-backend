package com.viladevcorp.hosteo.model.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
public class Job {

  /** Event that has finished (or will finish within 7 days) and has pending tasks. */
  private EventSchedulerDto event;

  /** Next event in the same apartment, if any (used to bound assignment scheduling dates). */
  private EventDto nextEvent;

  public Job(EventSchedulerDto event, EventDto nextEvent) {
    this.event = event;
    this.nextEvent = nextEvent;
  }
}
