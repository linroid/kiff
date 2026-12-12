package com.linroid.kiff

import com.linroid.kiff.container.ContainerRegistry
import com.linroid.kiff.delta.DeltaAlgorithm
import com.linroid.kiff.delta.RollingHashAlgorithm
import com.linroid.kiff.format.PatchFormat
import com.linroid.kiff.region.RegionPlanner
import com.linroid.kiff.region.TextAwareRegionPlanner
import com.linroid.kiff.text.LineDiffAlgorithm
import com.linroid.kiff.text.MyersDiffAlgorithm

/**
 * How [Kiff.createPatch] builds a patch.
 *
 * The reader needs no options. Each patch declares the version required to apply it.
 */
public class KiffOptions(
  /** The byte search inside every region. Any algorithm works with any structure. */
  public val algorithm: DeltaAlgorithm = RollingHashAlgorithm,
  /** Chooses how each leaf region of a container is described; see [RegionPlanner]. */
  public val planner: RegionPlanner = TextAwareRegionPlanner,
  /**
   * The formats Kiff takes apart: the file as a whole, and any region found inside it.
   *
   * Add a format here to have it recognised at either level. An empty registry describes every
   * file as plain bytes.
   */
  public val containers: ContainerRegistry = NestedContainers,
  /** The line diff behind regions described as text. */
  public val lineAlgorithm: LineDiffAlgorithm = MyersDiffAlgorithm(),
  /** Highest patch version the receiving reader supports. Use 1 for Kiff 1.x installs. */
  public val maxFormatVersion: Int = PatchFormat.LATEST
) {
  init {
    require(maxFormatVersion in PatchFormat.SUPPORTED) { "Unknown patch format $maxFormatVersion" }
  }

  /** Retain the original four-argument constructor and its default arguments. */
  public constructor(
    algorithm: DeltaAlgorithm = RollingHashAlgorithm,
    planner: RegionPlanner = TextAwareRegionPlanner,
    containers: ContainerRegistry = NestedContainers,
    lineAlgorithm: LineDiffAlgorithm = MyersDiffAlgorithm()
  ) : this(algorithm, planner, containers, lineAlgorithm, PatchFormat.LATEST)
}
