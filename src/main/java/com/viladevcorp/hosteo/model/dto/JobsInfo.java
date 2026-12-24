package com.viladevcorp.hosteo.model.dto;

import java.util.ArrayList;
import java.util.List;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
public class JobsInfo {

  /**
   * Events ending within 7 days (or still needing cleanup) with unassigned mandatory tasks, ordered
   * by endDate ascending.
   */
  private List<Job> unassignedJobs = new ArrayList<>();

  /**
   * Finished events (whose assignments can still be completed) with uncompleted assignments
   * (mandatory or extra), ordered by endDate ascending.
   */
  private List<Job> uncompletedJobs = new ArrayList<>();
}
