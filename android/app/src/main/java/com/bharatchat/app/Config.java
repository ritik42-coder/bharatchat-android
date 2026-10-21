package com.bharatchat.app;

/** Settings shared by the native code. */
public final class Config {
    private Config() {}

    /** Your Firebase Realtime Database address (used to decline calls from the notification). */
    public static final String DB_URL = "https://bharatchat-d37fa-default-rtdb.asia-southeast1.firebasedatabase.app";

    // notification channels (the number in the name changes if the sound/vibration settings ever change)
    public static final String CH_CALLS = "bc_calls_v1";
    public static final String CH_MESSAGES = "bc_messages_v1";
    public static final String CH_MISSED = "bc_missed_v1";

    public static final int NOTIF_CALL = 7001;      // the ringing notification
    public static final long CALL_TIMEOUT_MS = 45_000;

    // intent extras
    public static final String X_ACTION = "bc_action";        // answer | open_chat
    public static final String X_KIND = "kind";               // voice | video
    public static final String X_CALL_ID = "callId";
    public static final String X_CALLER_ID = "senderId";
    public static final String X_CALLEE_ID = "calleeId";
    public static final String X_CALLER_NAME = "senderName";
    public static final String X_FRIEND_ID = "friendId";

    // broadcasts
    public static final String ACTION_DECLINE = "com.bharatchat.app.DECLINE_CALL";
    public static final String ACTION_CALL_ENDED = "com.bharatchat.app.CALL_ENDED";

    // saved values
    public static final String PREFS = "bharatchat_native";
    public static final String P_TOKEN = "fcm_token";
    public static final String P_USER_ID = "user_id";
    public static final String P_USER_NAME = "user_name";
}
