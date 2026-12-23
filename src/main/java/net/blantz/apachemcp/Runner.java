// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Brian Lantz
package net.blantz.apachemcp;

import java.io.IOException;
import java.util.List;

/** Something that runs a command. */
@FunctionalInterface
interface Runner {

  /** A finished command: its exit code and everything it printed. */
  record Result(int exit, String output) {
    boolean ok() {
      return exit == 0;
    }
  }

  /**
   * Runs a command to its end.
   *
   * @param command the program and its arguments
   * @return how it ended
   * @throws IOException when it can't start or takes too long
   */
  Result run(List<String> command) throws IOException;
}
