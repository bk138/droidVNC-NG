/*
 * DroidVNC-NG constants definitions.
 *
 * Author: Christian Beier <info@christianbeier.net>
 *
 * Copyright (C) 2020 Kitchen Armor.
 *
 * You can redistribute and/or modify this program under the terms of the
 * GNU General Public License version 2 as published by the Free Software
 * Foundation.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General
 * Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along
 * with this program; if not, write to the Free Software Foundation, Inc.,
 * 59 Temple Place Suite 330, Boston, MA 02111-1307, USA.
 */

package net.christianbeier.droidvnc_ng;

public class Constants {
    /*
        user settings
     */
    public static final String PREFS_KEY_SETTINGS_INTERFACE = "settings_interface";
    public static final String PREFS_KEY_SETTINGS_PORT = "settings_port";
    public static final String PREFS_KEY_SETTINGS_PASSWORD = "settings_password" ;
    public static final String PREFS_KEY_SETTINGS_START_ON_BOOT = "settings_start_on_boot" ;
    public static final String PREFS_KEY_SETTINGS_USE_ROOT = "settings_use_root" ;
    public static final String PREFS_KEY_SETTINGS_START_ON_BOOT_DELAY = "settings_start_on_boot_delay" ;
    public static final String PREFS_KEY_SETTINGS_SCALING = "settings_scaling" ;
    public static final String PREFS_KEY_SETTINGS_VIEW_ONLY = "settings_view_only" ;
    public static final String PREFS_KEY_SETTINGS_SHOW_POINTERS = "settings_show_pointers" ;
    public static final String PREFS_KEY_SETTINGS_ACCESS_KEY = "settings_access_key";
    public static final String PREFS_KEY_SETTINGS_FILE_TRANSFER = "settings_file_transfer";
    public static final String PREFS_KEY_SETTINGS_CHORD_RECENTS = "settings_chord_recents";
    public static final String PREFS_KEY_SETTINGS_CHORD_HOME = "settings_chord_home";
    public static final String PREFS_KEY_SETTINGS_CHORD_BACK = "settings_chord_back";
    public static final String PREFS_KEY_SETTINGS_CHORD_POWER = "settings_chord_power";
    public static final String PREFS_KEY_SETTINGS_CHORD_VOLUME_UP = "settings_chord_volume_up";
    public static final String PREFS_KEY_SETTINGS_CHORD_VOLUME_DOWN = "settings_chord_volume_down";
    public static final String PREFS_KEY_SETTINGS_CHORD_ROTATE = "settings_chord_rotate";

    /*
        persisted runtime values shared between components
     */
    public static final String PREFS_KEY_SERVER_LAST_SCALING = "server_last_scaling" ;
    public static final String PREFS_KEY_INPUT_LAST_ENABLED = "input_last_enabled" ;
}
