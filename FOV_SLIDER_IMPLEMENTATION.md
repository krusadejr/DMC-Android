# FOV Slider Feature Implementation

## Summary
Added a "Personal Tweaks" section to the launcher UI with a Field of View (FOV) slider that allows adjusting the game's camera FOV angle from 60° to 110° (default 90°).

## Files Modified

### 1. `android/app/src/main/res/values/strings.xml`
**Changes:** Added string resources for the FOV feature
- `section_personal_tweaks`: "Personal Tweaks" section title
- `label_fov`: "Field of View (FOV)" label
- `fov_value`: Display format for FOV values (e.g., "90°")
- `fov_hint`: Help text explaining the FOV slider range and default

### 2. `android/app/src/main/res/layout/activity_launcher.xml`
**Changes:** Added UI layout for the Personal Tweaks section
- New `LinearLayout` section after "Controls & Options" and before "Detected DLCs"
- FOV SeekBar with:
  - ID: `seekFov`
  - Range: 0-50 (maps to 60°-110°)
  - Initial progress: 30 (represents 90° default)
  - Custom crimson tint color to match other controls
- FOV value display TextView (ID: `txtFovValue`)
- Hint text explaining FOV usage and limitations

### 3. `android/app/src/main/java/org/dmcrecomp/port/LauncherActivity.java`
**Changes:** Integrated FOV preference storage and UI handling

**Constants Added:**
```java
private static final String KEY_FOV        = "fov_degrees";
private static final int    FOV_MIN = 60;
private static final int    FOV_MAX = 110;
private static final int    FOV_DEFAULT = 90;
```

**UI Elements Added:**
```java
private SeekBar seekFov;
private TextView txtFovValue;
```

**Methods Added:**
- `fovDegrees()`: Returns current FOV value (60-110) from SeekBar progress
- `updateFovLabel()`: Updates the FOV value display text

**Modified Methods:**
- `initViews()`: Initialize FOV SeekBar with listener that:
  - Updates display on drag
  - Saves preferences on release
- `restoreSavedPreferences()`: Load FOV from SharedPreferences on app start
- `savePreferences(boolean)`: Save FOV value to SharedPreferences

**Updated Calls:**
- `ConfigGenerator.writeMobileConfigs()` now receives `fovDegrees()` parameter

### 4. `android/app/src/main/java/org/dmcrecomp/port/ConfigGenerator.java`
**Changes:** Added FOV parameter to config file generation

**Method Signatures Updated:**
All four overloaded versions of `writeMobileConfigs()` now include an `int fov` parameter:
- Default overloads pass FOV_DEFAULT (90)
- Full signature: `writeMobileConfigs(File, int, int, int, int, boolean, String, int fov)`

**Config Generation:**
- FOV value written to `DevilEngine.ini` under `[Engine.Engine]` section
- Key: `FOVAngle=<value>` (where value is 60-110)
- Synced to both app-private and active game config files

## How It Works

1. **User Interface**
   - New "Personal Tweaks" section appears in the launcher
   - SeekBar allows adjustment from 60° to 110°
   - Live display shows current value in degrees
   - Setting persists across app restarts (stored in SharedPreferences)

2. **Preference Storage**
   - FOV preference saved to: `dmc_recomp_launcher` SharedPreferences
   - Key: `fov_degrees`
   - Range: 60-110 degrees (default: 90)

3. **Game Configuration**
   - FOV value passed to ConfigGenerator when launching game
   - Written to `DevilEngine.ini` as `FOVAngle=<value>`
   - Applied by Unreal Engine 3 when initializing the camera

## Testing Notes

⚠️ **Important:** The hint text warns that FOV may not work correctly on all game scenes. This is a known limitation of UE3 camera settings on certain in-game cutscenes or specific scenes. Users should test their preferred FOV value in actual gameplay.

## Default Values
- Minimum: 60°
- Maximum: 110°
- Default: 90° (standard UE3 camera FOV)
- SeekBar max: 50 (steps from 60 to 110)

## UI Integration
The Personal Tweaks section maintains consistency with existing launcher design:
- Same styling as "Controls & Options" section
- Crimson accent color for interactive elements
- Descriptive hint text below the slider
- Responsive layout that works on all device sizes
