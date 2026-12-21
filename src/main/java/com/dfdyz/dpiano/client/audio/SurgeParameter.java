package com.dfdyz.dpiano.client.audio;

/** Scene 0 is global, 1 and 2 are A and B. Type 0, 1, 2 means integer, boolean, float.
 * The default is normalized, while min and max use Surge's internal parameter units. */
public record SurgeParameter(int index, String storageName, String uiIdentifier, int scene,
                             int group, int entry, int type, int controlType, float min, float max,
                             float defaultValue, String unit, boolean modulatable,
                             boolean deactivated, boolean extended) {}
