package org.maplibre.navigation.android.navigation.ui.v5.instruction.turnlane;

import static org.maplibre.navigation.core.navigation.NavigationConstants.STEP_MANEUVER_MODIFIER_RIGHT;
import static org.maplibre.navigation.core.navigation.NavigationConstants.STEP_MANEUVER_MODIFIER_STRAIGHT;
import static org.maplibre.navigation.core.navigation.NavigationConstants.TURN_LANE_INDICATION_LEFT;
import static org.maplibre.navigation.core.navigation.NavigationConstants.TURN_LANE_INDICATION_RIGHT;
import static org.maplibre.navigation.core.navigation.NavigationConstants.TURN_LANE_INDICATION_SLIGHT_LEFT;
import static org.maplibre.navigation.core.navigation.NavigationConstants.TURN_LANE_INDICATION_SLIGHT_RIGHT;
import static org.maplibre.navigation.core.navigation.NavigationConstants.TURN_LANE_INDICATION_STRAIGHT;
import static org.maplibre.navigation.core.navigation.NavigationConstants.TURN_LANE_INDICATION_UTURN;

public class TurnLaneViewData {

  static final String DRAW_LANE_SLIGHT_RIGHT = "draw_lane_slight_right";
  static final String DRAW_LANE_RIGHT = "draw_lane_right";
  static final String DRAW_LANE_STRAIGHT = "draw_lane_straight";
  static final String DRAW_LANE_UTURN = "draw_lane_uturn";
  static final String DRAW_LANE_RIGHT_ONLY = "draw_lane_right_only";
  static final String DRAW_LANE_STRAIGHT_ONLY = "draw_lane_straight_only";

  private boolean shouldFlip;
  private String drawMethod;

  public TurnLaneViewData(String laneIndications, String maneuverModifier) {
    buildDrawData(laneIndications, maneuverModifier);
  }

  boolean shouldBeFlipped() {
    return shouldFlip;
  }

  public String getDrawMethod() {
    return drawMethod;
  }

  private void buildDrawData(String laneIndications, String maneuverModifier) {
    if (laneIndications == null || laneIndications.isEmpty()) {
      return;
    }

    // U-turn
    if (laneIndications.contentEquals(TURN_LANE_INDICATION_UTURN)) {
      drawMethod = DRAW_LANE_UTURN;
      shouldFlip = true;
      return;
    }

    // Straight (or OSRM "through")
    if (laneIndications.contentEquals(TURN_LANE_INDICATION_STRAIGHT) || laneIndications.contentEquals("through")) {
      drawMethod = DRAW_LANE_STRAIGHT;
      return;
    }

    // Right, sharp right, left, or sharp left
    if (laneIndications.contentEquals(TURN_LANE_INDICATION_RIGHT) || laneIndications.contentEquals("sharp right")) {
      drawMethod = DRAW_LANE_RIGHT;
      return;
    } else if (laneIndications.contentEquals(TURN_LANE_INDICATION_LEFT) || laneIndications.contentEquals("sharp left")) {
      drawMethod = DRAW_LANE_RIGHT;
      shouldFlip = true;
      return;
    }

    // Slight right or slight left
    if (laneIndications.contentEquals(TURN_LANE_INDICATION_SLIGHT_RIGHT)) {
      drawMethod = DRAW_LANE_SLIGHT_RIGHT;
      return;
    } else if (laneIndications.contentEquals(TURN_LANE_INDICATION_SLIGHT_LEFT)) {
      drawMethod = DRAW_LANE_SLIGHT_RIGHT;
      shouldFlip = true;
      return;
    }

    // Straight and right or left (including through/slight variants)
    if (isStraightPlusIndication(laneIndications, TURN_LANE_INDICATION_RIGHT)) {
      setDrawMethodWithModifier(maneuverModifier);
    } else if (isStraightPlusIndication(laneIndications, TURN_LANE_INDICATION_LEFT)) {
      setDrawMethodWithModifier(maneuverModifier);
      shouldFlip = true;
    }
  }

  private void setDrawMethodWithModifier(String maneuverModifier) {
    String safeModifier = maneuverModifier == null ? "" : maneuverModifier;
    if (safeModifier.contains(STEP_MANEUVER_MODIFIER_RIGHT) || safeModifier.contains("left")) {
      drawMethod = DRAW_LANE_RIGHT_ONLY;
    } else if (safeModifier.contains(STEP_MANEUVER_MODIFIER_STRAIGHT) || safeModifier.contains("through")) {
      drawMethod = DRAW_LANE_STRAIGHT_ONLY;
    } else {
      drawMethod = DRAW_LANE_RIGHT_ONLY;
    }
  }

  private boolean isStraightPlusIndication(String laneIndications, String turnLaneIndication) {
    boolean hasStraight = laneIndications.contains(TURN_LANE_INDICATION_STRAIGHT)
      || laneIndications.contains("through");
    return hasStraight && laneIndications.contains(turnLaneIndication);
  }
}
