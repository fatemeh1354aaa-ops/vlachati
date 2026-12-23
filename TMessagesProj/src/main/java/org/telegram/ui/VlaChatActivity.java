package org.telegram.ui;

import android.app.Activity;
import android.content.Intent;
import android.Manifest;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.provider.ContactsContract;
import android.telephony.PhoneNumberUtils;
import android.net.Uri;
import android.app.AlertDialog;
import android.graphics.Color;
import java.net.URL;
import java.net.HttpURLConnection;
import android.widget.ImageView;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Locale;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.VlaChatRepository;
import org.telegram.messenger.VlaSupabaseClient;
import org.telegram.messenger.VlaSupabaseChannels;
import org.telegram.messenger.VlaSupabaseMessaging;
import org.telegram.messenger.VlaSupabaseRealtime;
import org.telegram.messenger.VlaSupabaseGroupCall;
import org.telegram.messenger.VlaSupabaseDirectCall;
import org.telegram.messenger.VlaIceServers;
import org.webrtc.AudioSource;
import org.webrtc.AudioTrack;
import org.webrtc.MediaConstraints;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.audio.JavaAudioDeviceModule;

/**
 * VlaChati's Supabase-backed launcher and basic chat client.
 * Telegram's legacy conversation screens are no longer the launcher path.
 */
public final class VlaChatActivity extends Activity {
    private static final int PURPLE = Color.rgb(124, 58, 237);
    private static final int DARK = Color.rgb(36, 24, 61);
    private static final int BG = Color.rgb(248, 246, 252);

    private LinearLayout root;
    private LinearLayout content;
    private LinearLayout listContainer;
    private VlaSupabaseClient.Session session;
    private String currentChatId;
    private String currentChatTitle;
    private boolean currentIsChannel;
    private boolean currentCanPost;
    private LinearLayout currentMessagesView;
    private ScrollView currentMessagesScroll;
    private String lastRenderedChatId;
    private String lastRenderedMessagesSignature;
    private final Handler syncHandler = new Handler(Looper.getMainLooper());
    private final Runnable messageSyncTask = new Runnable() {
        @Override
        public void run() {
            if (session == null || currentChatId == null || currentMessagesView == null
                    || isFinishing()) return;
            loadMessages(currentMessagesView);
            syncHandler.postDelayed(this, realtimeConnected ? 30000 : 5000);
        }
    };
    private static final int PICK_ATTACHMENT = 7301;
    private static final int REQUEST_PHONE_CONTACTS = 7302;
    private boolean phoneContactsPermissionRequestedThisRun;
    private VlaSupabaseRealtime messageRealtime;
    private volatile boolean realtimeConnected;
    private PeerConnectionFactory callPeerFactory;
    private JavaAudioDeviceModule callAudioModule;
    private AudioSource callAudioSource;
    private AudioTrack callAudioTrack;
    private VlaSupabaseGroupCall activeGroupCall;
    private VlaSupabaseDirectCall activeDirectCall;
    private AlertDialog activeCallDialog;
    private boolean callMuted;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(PURPLE);
        getWindow().setNavigationBarColor(Color.WHITE);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        showMessage("در حال اتصال امن به سوپابیس…");
        VlaSupabaseClient.Result<VlaSupabaseClient.Session> saved =
                VlaSupabaseClient.restoreSession(this);
        if (saved.success) {
            VlaSupabaseClient.refreshSession(this, refreshed -> {
                if (refreshed.success) {
                    onSessionReady(refreshed.data);
                } else {
                    startAnonymousSession();
                }
            });
        } else {
            startAnonymousSession();
        }
    }

    private void startAnonymousSession() {
        VlaSupabaseClient.signInAnonymously(this, result -> {
            if (!result.success) {
                showMessage("اتصال به سوپابیس انجام نشد: " + safe(result.error));
                return;
            }
            onSessionReady(result.data);
        });
    }

    private void onSessionReady(VlaSupabaseClient.Session value) {
        session = value;
        VlaChatRepository.setPresence(session, true, ignored -> { });
        VlaChatRepository.loadMyProfile(session, profile -> {
            if (profile.success) {
                showChats();
                requestPhoneContactsPermissionOnStartup();
            } else if (profile.statusCode == 404) {
                showOnboarding();
                requestPhoneContactsPermissionOnStartup();
            } else {
                showMessage("خطا در دریافت پروفایل: " + safe(profile.error));
            }
        });
    }

    private void showMessage(String message) {
        buildBase();
        TextView text = text(message, 17, DARK, false);
        text.setGravity(Gravity.CENTER);
        content.addView(text, new LinearLayout.LayoutParams(-1, -1));
    }

    private void showOnboarding() {
        buildBase();
        addHeader("ساخت حساب VlaChati");
        addText("نام نمایشی");
        EditText name = field("نامی که دیگران می‌بینند");
        content.addView(name);
        addText("بیوگرافی (اختیاری)");
        EditText bio = field("چند کلمه درباره خودت");
        content.addView(bio);
        addText("کد کشور");
        EditText country = field("+98");
        country.setText("+98");
        country.setInputType(InputType.TYPE_CLASS_PHONE);
        content.addView(country);
        addText("شماره تلفن");
        EditText phone = field("بدون صفر ابتدایی");
        phone.setInputType(InputType.TYPE_CLASS_PHONE);
        content.addView(phone);
        Button save = button("ادامه");
        content.addView(save, marginParams());
        save.setOnClickListener(v -> {
            String dial = country.getText().toString().trim().replace(" ", "");
            String digits = phone.getText().toString().replaceAll("[^0-9]", "");
            if (!dial.startsWith("+")) {
                toast("کد کشور باید با + شروع شود");
                return;
            }
            String e164 = dial + digits;
            save.setEnabled(false);
            VlaSupabaseClient.saveOnboardingProfile(
                    name.getText().toString(),
                    bio.getText().toString(),
                    e164,
                    session,
                    result -> {
                        save.setEnabled(true);
                        if (result.success) {
                            showChats();
                        } else {
                            toast("ذخیره پروفایل ناموفق بود: " + safe(result.error));
                        }
                    });
        });
        addText("حساب بدون پیامک، رمز یا ایمیل ساخته می‌شود. شماره تلفن به‌صورت خصوصی ذخیره می‌شود.");
    }

    private void showChats() {
        stopDirectCallWatcher();
        stopMessageSync();
        currentMessagesView = null;
        currentMessagesScroll = null;
        lastRenderedChatId = null;
        lastRenderedMessagesSignature = null;
        currentChatId = null;
        buildBase();
        LinearLayout header = addHeader("VlaChati");
        Button refresh = button("به‌روزرسانی");
        header.addView(refresh, wrapParams());
        refresh.setOnClickListener(v -> loadChatsIntoView());
        Button notifications = button("اعلان‌ها");
        header.addView(notifications, wrapParams());
        notifications.setOnClickListener(v -> showNotifications());
        Button group = button("گروه جدید");
        header.addView(group, wrapParams());
        group.setOnClickListener(v -> createGroupDialog());
        Button channel = button("کانال جدید");
        header.addView(channel, wrapParams());
        channel.setOnClickListener(v -> createChannelDialog());
        Button browseChannels = button("کانال‌ها");
        header.addView(browseChannels, wrapParams());
        browseChannels.setOnClickListener(v -> showChannelsDirectory(""));
        Button contacts = button("مخاطبین");
        header.addView(contacts, wrapParams());
        contacts.setOnClickListener(v -> showContacts());
        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        content.addView(listContainer, new LinearLayout.LayoutParams(-1, 0, 1));
        loadChatsIntoView();
    }

    private void loadChatsIntoView() {
        if (session == null) return;
        if (listContainer == null) return;
        listContainer.removeAllViews();
        TextView loading = text("در حال دریافت گفتگوها…", 15, DARK, false);
        listContainer.addView(loading);
        VlaChatRepository.loadChats(session, result -> {
            listContainer.removeAllViews();
            if (!result.success) {
                listContainer.addView(text("دریافت گفتگوها ناموفق بود: " + safe(result.error),
                        15, DARK, false));
                return;
            }
            JSONArray chats = result.data;
            if (chats.length() == 0) {
                listContainer.addView(text("هنوز گفتگویی نداری. می‌تونی یک گروه جدید بسازی.",
                        16, DARK, false));
                return;
            }
            for (int i = 0; i < chats.length(); i++) {
                JSONObject chat = chats.optJSONObject(i);
                if (chat == null) continue;
                String id = chat.optString("id", "");
                String type = chat.optString("chat_type", "direct");
                String title = chat.optString("title", "");
                if (title.isEmpty()) title = "group".equals(type) ? "گروه بدون نام" : "گفتگوی شخصی";
                final String chatId = id;
                final String chatTitle = title;
                Button item = button(title + ("group".equals(type) ? "  ·  گروه" : ("channel".equals(type) ? "  ·  کانال" : "  ·  خصوصی")));
                item.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
                listContainer.addView(item, marginParams());
                item.setOnClickListener(v -> openChat(chatId, chatTitle));
            }
        });
    }

    private void createGroupDialog() {
        EditText title = field("نام گروه");
        EditText description = field("توضیحات (اختیاری)");
        LinearLayout fields = new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(24, 12, 24, 4);
        fields.addView(title);
        fields.addView(description);
        new AlertDialog.Builder(this)
                .setTitle("ساخت گروه")
                .setView(fields)
                .setNegativeButton("لغو", null)
                .setPositiveButton("ساخت", (dialog, which) -> {
                    String groupName = title.getText().toString().trim();
                    if (groupName.isEmpty()) {
                        toast("نام گروه را وارد کن");
                        return;
                    }
                    VlaChatRepository.createGroup(session, groupName,
                            description.getText().toString(), result -> {
                                if (result.success) {
                                    String createdGroupId = result.data;
                                    toast("گروه ساخته شد");
                                    loadChatsIntoView();
                                    new AlertDialog.Builder(this)
                                            .setTitle("افزودن اعضای گروه")
                                            .setMessage("می‌خواهی همین حالا کاربران سوپابیس را به گروه اضافه کنی؟")
                                            .setNegativeButton("بعداً", (d, w) -> openChat(createdGroupId, groupName))
                                            .setPositiveButton("افزودن عضو", (d, w) -> {
                                                openChat(createdGroupId, groupName);
                                                showAddChannelMember(createdGroupId);
                                            }).show();
                                } else {
                                    toast("ساخت گروه ناموفق بود: " + safe(result.error));
                                }
                            });
                }).show();
    }


    private void createChannelDialog() {
        EditText title = field("نام کانال");
        EditText description = field("توضیحات کانال (اختیاری)");
        android.widget.CheckBox publicChannel = new android.widget.CheckBox(this);
        publicChannel.setText("کانال عمومی و قابل جست‌وجو باشد");
        publicChannel.setTextColor(DARK);
        publicChannel.setChecked(true);
        LinearLayout fields = new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(24, 12, 24, 4);
        fields.addView(title);
        fields.addView(description);
        fields.addView(publicChannel);
        new AlertDialog.Builder(this)
                .setTitle("ساخت کانال در سوپابیس")
                .setView(fields)
                .setNegativeButton("لغو", null)
                .setPositiveButton("ساخت کانال", (dialog, which) -> {
                    VlaSupabaseChannels.createChannel(title.getText().toString(),
                            description.getText().toString(), publicChannel.isChecked(),
                            session, result -> {
                                if (result.success) {
                                    JSONObject channel = result.data;
                                    String id = channel.optString("id", "");
                                    String name = channel.optString("title", "کانال");
                                    toast("کانال در سوپابیس ساخته شد");
                                    if (!id.isEmpty()) openChat(id, name);
                                } else {
                                    toast("ساخت کانال ناموفق بود: " + safe(result.error));
                                }
                            });
                }).show();
    }


    /** Supabase-only contacts directory. Phone-book/MTProto contacts are not mixed in. */
    private void showContacts() {
        stopMessageSync();
        currentMessagesView = null;
        currentMessagesScroll = null;
        currentChatId = null;
        buildBase();
        LinearLayout header = addHeader("مخاطبین سوپابیس");
        Button back = button("بازگشت");
        header.addView(back, wrapParams());
        back.setOnClickListener(v -> showChats());
        Button searchUsers = button("جست‌وجوی کاربر");
        header.addView(searchUsers, wrapParams());
        searchUsers.setOnClickListener(v -> showContactSearch());
        Button phonePrivacy = button("تنظیم پیدا شدن با شماره تلفن");
        content.addView(phonePrivacy, marginParams());
        phonePrivacy.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("پیدا شدن با شماره تلفن")
                .setMessage("اگر فعالش کنی، افرادی که شماره‌ات را در مخاطبین گوشی‌شان دارند می‌توانند حساب VlaChati تو را پیدا کنند. خود شماره تلفنت نمایش داده نمی‌شود.")
                .setPositiveButton("فعال کردن", (d, w) ->
                        VlaChatRepository.setPhoneDiscoverability(session, true, saved -> {
                            if (saved.success) toast("پیدا شدن با شماره فعال شد");
                            else toast("ذخیره تنظیم ناموفق بود: " + safe(saved.error));
                        }))
                .setNeutralButton("غیرفعال کردن", (d, w) ->
                        VlaChatRepository.setPhoneDiscoverability(session, false, saved -> {
                            if (saved.success) toast("پیدا شدن با شماره غیرفعال شد");
                            else toast("ذخیره تنظیم ناموفق بود: " + safe(saved.error));
                        }))
                .setNegativeButton("بستن", null).show());
        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        content.addView(listContainer, new LinearLayout.LayoutParams(-1, 0, 1));
        if (android.os.Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
            showPhoneContacts();
        } else {
            loadSupabaseContacts();
        }
    }

    private void requestPhoneContactsPermissionOnStartup() {
        if (phoneContactsPermissionRequestedThisRun || android.os.Build.VERSION.SDK_INT < 23) return;
        phoneContactsPermissionRequestedThisRun = true;
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.READ_CONTACTS}, REQUEST_PHONE_CONTACTS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_PHONE_CONTACTS) {
            // The phonebook is loaded when the user opens the Contacts screen.
        }
    }

    private void showPhoneContacts() {
        if (listContainer == null || session == null) return;
        listContainer.removeAllViews();
        listContainer.addView(text("در حال بررسی مخاطبین گوشی…", 15, DARK, false));
        LinkedHashMap<String, String> localContacts = new LinkedHashMap<>();
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                            ContactsContract.CommonDataKinds.Phone.NUMBER},
                    null, null, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC");
            if (cursor != null) {
                int nameColumn = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME);
                int numberColumn = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER);
                while (cursor.moveToNext() && localContacts.size() < 300) {
                    String name = nameColumn >= 0 ? cursor.getString(nameColumn) : "مخاطب";
                    String raw = numberColumn >= 0 ? cursor.getString(numberColumn) : "";
                    String normalized = normalizeContactPhone(raw);
                    if (normalized != null) {
                        localContacts.put(normalized, name == null || name.trim().isEmpty() ? "مخاطب" : name);
                    }
                }
            }
        } catch (SecurityException e) {
            listContainer.removeAllViews();
            listContainer.addView(text("دسترسی به مخاطبین داده نشده است.", 15, DARK, false));
            return;
        } finally {
            if (cursor != null) cursor.close();
        }
        if (localContacts.isEmpty()) {
            listContainer.removeAllViews();
            listContainer.addView(text("شمارهٔ قابل‌استفاده‌ای در مخاطبین پیدا نشد.", 15, DARK, false));
            return;
        }
        JSONArray numbers = new JSONArray();
        for (String number : localContacts.keySet()) numbers.put(number);
        VlaChatRepository.matchPhoneContacts(session, numbers, matched -> {
            if (isFinishing() || listContainer == null) return;
            listContainer.removeAllViews();
            if (!matched.success) {
                listContainer.addView(text("پیدا کردن کاربران ناموفق بود: " + safe(matched.error), 15, DARK, false));
                return;
            }
            JSONArray users = matched.data;
            if (users.length() == 0) {
                listContainer.addView(text("هیچ‌کدام از مخاطبینت حساب قابل‌پیدا شدن در VlaChati ندارند.", 15, DARK, false));
                return;
            }
            for (int i = 0; i < users.length(); i++) {
                JSONObject user = users.optJSONObject(i);
                if (user == null) continue;
                String userId = user.optString("user_id", "");
                String displayName = user.optString("display_name", "کاربر VlaChati");
                String username = user.optString("username", "");
                String matchedPhone = user.optString("matched_phone", "");
                String localName = localContacts.get(matchedPhone);
                String label = (localName == null || localName.isEmpty() ? displayName : localName)
                        + "  ·  " + displayName
                        + (username.isEmpty() ? "" : "  ·  @" + username);
                Button item = button(label);
                item.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
                listContainer.addView(item, marginParams());
                item.setOnClickListener(v -> VlaChatRepository.createDirectChat(session, userId, direct -> {
                    if (direct.success) openChat(direct.data, displayName);
                    else toast("شروع گفتگو ناموفق بود: " + safe(direct.error));
                }));
            }
        });
    }

    private String normalizeContactPhone(String raw) {
        if (raw == null) return null;
        String value = raw.trim();
        if (value.isEmpty()) return null;
        StringBuilder westernDigits = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            int digit = Character.digit(ch, 10);
            if (digit >= 0) westernDigits.append((char) ('0' + digit));
            else if (ch == '+' && westernDigits.length() == 0) westernDigits.append(ch);
        }
        String normalized = PhoneNumberUtils.normalizeNumber(westernDigits.toString());
        if (normalized == null || normalized.replace("+", "").length() < 7) return null;
        if (normalized.startsWith("+")) return normalized;
        if (normalized.startsWith("00")) return "+" + normalized.substring(2);
        if (normalized.startsWith("09") && normalized.length() == 11) return "+98" + normalized.substring(1);
        return PhoneNumberUtils.formatNumberToE164(normalized, Locale.getDefault().getCountry());
    }

    private void loadSupabaseContacts() {
        if (session == null || listContainer == null) return;
        listContainer.removeAllViews();
        listContainer.addView(text("در حال دریافت مخاطبین…", 15, DARK, false));
        VlaChatRepository.loadContacts(session, result -> {
            if (listContainer == null || isFinishing()) return;
            listContainer.removeAllViews();
            if (!result.success) {
                listContainer.addView(text("دریافت مخاطبین ناموفق بود: " + safe(result.error),
                        15, DARK, false));
                return;
            }
            JSONArray rows = result.data;
            if (rows.length() == 0) {
                listContainer.addView(text("هنوز مخاطبی ذخیره نکردی. از جست‌وجوی کاربر می‌تونی مخاطب اضافه کنی.",
                        15, DARK, false));
                return;
            }
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                String userId = row.optString("contact_user_id", "");
                if (userId.isEmpty()) continue;
                String profileQuery = "profiles?select=id,username,display_name,bio,avatar_url&id=eq."
                        + Uri.encode(userId) + "&limit=1";
                VlaSupabaseClient.requestRest(profileQuery, "GET", null, session, profileResult -> {
                    if (listContainer == null || !profileResult.success) return;
                    try {
                        JSONArray profiles = new JSONArray(profileResult.data == null ? "[]" : profileResult.data);
                        if (profiles.length() == 0) return;
                        JSONObject profile = profiles.getJSONObject(0);
                        String name = profile.optString("display_name", "");
                        if (name.isEmpty()) name = profile.optString("username", "کاربر سوپابیس");
                        final String displayName = name;
                        Button item = button(displayName + "  ·  @" + profile.optString("username", ""));
                        item.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
                        listContainer.addView(item, marginParams());
                        item.setOnClickListener(v -> VlaChatRepository.createDirectChat(session, userId,
                                direct -> {
                                    if (direct.success) openChat(direct.data, displayName);
                                    else toast("شروع گفتگو ناموفق بود: " + safe(direct.error));
                                }));
                        item.setOnLongClickListener(v -> {
                            new AlertDialog.Builder(this).setTitle("حذف مخاطب")
                                    .setMessage("این کاربر از فهرست مخاطبین حذف شود؟")
                                    .setNegativeButton("لغو", null)
                                    .setPositiveButton("حذف", (d, w) ->
                                            VlaChatRepository.removeContact(session, userId, removed -> {
                                                if (removed.success) {
                                                    toast("مخاطب حذف شد");
                                                    loadSupabaseContacts();
                                                } else toast("حذف مخاطب ناموفق بود: " + safe(removed.error));
                                            })).show();
                            return true;
                        });
                    } catch (Exception ignored) { }
                });
            }
        });
    }

    private void showContactSearch() {
        EditText search = field("نام نمایشی یا نام کاربری");
        LinearLayout results = new LinearLayout(this);
        results.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(results);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.addView(search);
        panel.addView(scroll, new LinearLayout.LayoutParams(-1, (int) (280 * getResources().getDisplayMetrics().density)));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("جست‌وجوی کاربران سوپابیس")
                .setView(panel)
                .setNegativeButton("بستن", null)
                .create();
        search.setSingleLine(true);
        search.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        search.addTextChangedListener(new android.text.TextWatcher() {
            private Runnable pending;
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                results.removeAllViews();
                String term = s == null ? "" : s.toString().trim();
                if (term.length() < 2) {
                    results.addView(text("برای جست‌وجو حداقل دو نویسه وارد کن.", 14, DARK, false));
                    return;
                }
                VlaSupabaseChannels.searchProfiles(term, 30, session, found -> {
                    if (!dialog.isShowing() || !term.equals(search.getText().toString().trim())) return;
                    results.removeAllViews();
                    if (!found.success) {
                        results.addView(text("جست‌وجو ناموفق بود: " + safe(found.error), 14, DARK, false));
                        return;
                    }
                    if (found.data.length() == 0) {
                        results.addView(text("کاربری پیدا نشد.", 14, DARK, false));
                        return;
                    }
                    for (int i = 0; i < found.data.length(); i++) {
                        JSONObject profile = found.data.optJSONObject(i);
                        if (profile == null) continue;
                        String id = profile.optString("id", "");
                        String name = profile.optString("display_name", "");
                        if (name.isEmpty()) name = profile.optString("username", "کاربر");
                        String username = profile.optString("username", "");
                        final String displayName = name;
                        Button user = button(name + (username.isEmpty() ? "" : "  ·  @" + username));
                        user.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
                        results.addView(user, marginParams());
                        user.setOnClickListener(v -> new AlertDialog.Builder(this)
                                .setTitle(displayName)
                                .setMessage("این کاربر به مخاطبینت اضافه شود؟")
                                .setNegativeButton("لغو", null)
                                .setPositiveButton("افزودن", (d, w) ->
                                        VlaChatRepository.addContact(session, id, added -> {
                                            if (added.success) {
                                                toast("مخاطب اضافه شد");
                                                dialog.dismiss();
                                                showContacts();
                                            } else toast("افزودن مخاطب ناموفق بود: " + safe(added.error));
                                        })).show());
                    }
                });
            }
            @Override public void afterTextChanged(android.text.Editable s) { }
        });
        dialog.show();
    }

    private void showChannelsDirectory(String initialQuery) {
        stopMessageSync();
        currentMessagesView = null;
        currentMessagesScroll = null;
        currentChatId = null;
        buildBase();
        LinearLayout header = addHeader("کانال‌های سوپابیس");
        Button back = button("بازگشت");
        header.addView(back, wrapParams());
        back.setOnClickListener(v -> showChats());

        LinearLayout searchRow = new LinearLayout(this);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        EditText query = field("جست‌وجوی کانال عمومی");
        query.setSingleLine(true);
        query.setText(initialQuery == null ? "" : initialQuery);
        searchRow.addView(query, new LinearLayout.LayoutParams(0, -2, 1));
        Button search = button("جست‌وجو");
        searchRow.addView(search, wrapParams());
        content.addView(searchRow, marginParams());

        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        content.addView(listContainer, new LinearLayout.LayoutParams(-1, 0, 1));
        search.setOnClickListener(v -> loadChannelDirectory(query.getText().toString()));
        query.setOnEditorActionListener((view, actionId, event) -> {
            loadChannelDirectory(query.getText().toString());
            return true;
        });
        loadChannelDirectory(query.getText().toString());
    }

    private void loadChannelDirectory(String searchText) {
        if (listContainer == null || session == null) return;
        listContainer.removeAllViews();
        listContainer.addView(text("در حال دریافت کانال‌های سوپابیس…", 15, DARK, false));
        VlaSupabaseChannels.loadMyChannels(session, mine -> {
            if (!mine.success) {
                if (listContainer != null) {
                    listContainer.removeAllViews();
                    listContainer.addView(text("دریافت کانال‌های من ناموفق بود: "
                            + safe(mine.error), 14, DARK, false));
                }
                return;
            }
            VlaSupabaseChannels.searchPublicChannels(searchText, 40, session, found -> {
                if (listContainer == null) return;
                listContainer.removeAllViews();
                if (!found.success) {
                    listContainer.addView(text("جست‌وجوی کانال ناموفق بود: "
                            + safe(found.error), 14, DARK, false));
                    return;
                }
                JSONArray mineRows = mine.data;
                JSONArray foundRows = found.data;
                java.util.HashSet<String> myIds = new java.util.HashSet<>();
                listContainer.addView(text("کانال‌های من", 17, PURPLE, true));
                if (mineRows.length() == 0) {
                    listContainer.addView(text("هنوز عضو کانالی نیستی.", 14, DARK, false));
                }
                for (int i = 0; i < mineRows.length(); i++) {
                    JSONObject row = mineRows.optJSONObject(i);
                    if (row == null) continue;
                    String id = row.optString("id", "");
                    String name = row.optString("title", "کانال");
                    myIds.add(id);
                    Button item = button(name + "  ·  کانال من");
                    item.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
                    listContainer.addView(item, marginParams());
                    item.setOnClickListener(v -> openChat(id, name));
                }
                TextView publicHeader = text("کانال‌های عمومی و قابل جست‌وجو", 17, PURPLE, true);
                publicHeader.setPadding(0, 14, 0, 4);
                listContainer.addView(publicHeader);
                if (foundRows.length() == 0) {
                    listContainer.addView(text("کانال عمومی‌ای با این جست‌وجو پیدا نشد.",
                            14, DARK, false));
                }
                for (int i = 0; i < foundRows.length(); i++) {
                    JSONObject row = foundRows.optJSONObject(i);
                    if (row == null) continue;
                    String id = row.optString("id", "");
                    if (myIds.contains(id)) continue;
                    String name = row.optString("title", "کانال");
                    String description = row.optString("description", "");
                    Button item = button(name + "  ·  عمومی");
                    item.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
                    listContainer.addView(item, marginParams());
                    item.setOnClickListener(v -> new AlertDialog.Builder(this)
                            .setTitle(name)
                            .setMessage(description.isEmpty()
                                    ? "برای دیدن پیام‌های این کانال باید عضو شوی."
                                    : description + "\\n\\nبرای دیدن پیام‌ها عضو کانال شو.")
                            .setNegativeButton("بستن", null)
                            .setPositiveButton("عضویت و مشاهده", (dialog, which) ->
                                    VlaSupabaseChannels.joinPublicChannel(id, session, joined -> {
                                        if (joined.success) {
                                            toast("به کانال پیوستی");
                                            openChat(id, name);
                                        } else {
                                            toast("عضویت ناموفق بود: " + safe(joined.error));
                                        }
                                    })).show());
                }
            });
        });
    }

    private void openChat(String chatId, String title) {
        if (chatId == null || chatId.isEmpty()) return;
        stopDirectCallWatcher();
        stopMessageSync();
        currentChatId = chatId;
        lastRenderedChatId = null;
        lastRenderedMessagesSignature = null;
        currentChatTitle = title;
        currentIsChannel = false;
        currentCanPost = false;
        buildBase();
        LinearLayout header = addHeader(title);
        Button back = button("بازگشت");
        header.addView(back, wrapParams());
        back.setOnClickListener(v -> showChats());
        Button chatInfo = button("مدیریت");
        header.addView(chatInfo, wrapParams());
        chatInfo.setVisibility(View.GONE);
        chatInfo.setOnClickListener(v -> showChannelActions(chatId, title));
        Button voiceCall = button("گفتگوی صوتی گروهی");
        header.addView(voiceCall, wrapParams());
        voiceCall.setVisibility(View.GONE);
        voiceCall.setOnClickListener(v -> startGroupVoiceCall(chatId, title, voiceCall));
        Button directCall = button("تماس صوتی");
        header.addView(directCall, wrapParams());
        directCall.setVisibility(View.GONE);
        directCall.setOnClickListener(v -> startDirectAudioCall(chatId, title, directCall));
        ScrollView scroll = new ScrollView(this);
        LinearLayout messages = new LinearLayout(this);
        messages.setOrientation(LinearLayout.VERTICAL);
        messages.setPadding(12, 8, 12, 8);
        scroll.addView(messages);
        content.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        currentMessagesView = messages;
        currentMessagesScroll = scroll;
        loadMessages(messages);
        startMessageSync();

        LinearLayout composer = new LinearLayout(this);
        composer.setGravity(Gravity.CENTER_VERTICAL);
        composer.setPadding(8, 8, 8, 8);
        EditText input = field("پیام بنویس…");
        composer.addView(input, new LinearLayout.LayoutParams(0, -2, 1));
        Button attach = button("فایل");
        composer.addView(attach, wrapParams());
        attach.setOnClickListener(v -> pickAttachment());
        Button send = button("ارسال");
        composer.addView(send, wrapParams());
        content.addView(composer);
        VlaChatRepository.loadChatDetails(session, chatId, details -> {
            if (!details.success || !chatId.equals(currentChatId)) return;
            JSONObject chat = details.data;
            String type = chat.optString("chat_type", "direct");
            currentIsChannel = "channel".equals(type);
            voiceCall.setVisibility("group".equals(type) ? View.VISIBLE : View.GONE);
            directCall.setVisibility("direct".equals(type) ? View.VISIBLE : View.GONE);
            if ("direct".equals(type)) watchDirectIncomingCalls(chatId, title);
            else stopDirectCallWatcher();
            String memberQuery = "chat_members?select=role&chat_id=eq." + Uri.encode(chatId)
                    + "&user_id=eq." + Uri.encode(session.userId) + "&limit=1";
            VlaSupabaseClient.requestRest(memberQuery, "GET", null, session, membership -> {
                if (!chatId.equals(currentChatId)) return;
                String role = "";
                try {
                    JSONArray members = new JSONArray(membership.data == null ? "[]" : membership.data);
                    if (membership.success && members.length() > 0) {
                        role = members.getJSONObject(0).optString("role", "member");
                    }
                } catch (Exception ignored) { }
                boolean owner = session.userId.equals(chat.optString("created_by", ""));
                currentCanPost = !currentIsChannel || owner || "owner".equals(role) || "admin".equals(role);
                chatInfo.setVisibility(View.VISIBLE);
                if (currentIsChannel && !currentCanPost) composer.setVisibility(View.GONE);
            });
        });
        send.setOnClickListener(v -> {
            String body = input.getText().toString();
            if (body.trim().isEmpty()) return;
            send.setEnabled(false);
            VlaChatRepository.sendTextMessage(session, chatId, body, result -> {
                send.setEnabled(true);
                if (result.success) {
                    input.setText("");
                    loadMessages(messages);
                } else {
                    toast("ارسال پیام ناموفق بود: " + safe(result.error));
                }
            });
        });
    }



    private boolean ensureCallMediaPermission() {
        if (android.os.Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 7310);
            toast("برای تماس، اجازهٔ میکروفون را بده و دوباره تلاش کن.");
            return false;
        }
        return true;
    }

    private boolean prepareCallMedia() {
        try {
            if (callPeerFactory != null && callAudioTrack != null) return true;
            PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(getApplicationContext())
                            .createInitializationOptions());
            callAudioModule = JavaAudioDeviceModule.builder(getApplicationContext()).createAudioDeviceModule();
            callPeerFactory = PeerConnectionFactory.builder()
                    .setAudioDeviceModule(callAudioModule)
                    .createPeerConnectionFactory();
            callAudioSource = callPeerFactory.createAudioSource(new MediaConstraints());
            callAudioTrack = callPeerFactory.createAudioTrack("vlachati-call-audio", callAudioSource);
            callAudioTrack.setEnabled(true);
            return true;
        } catch (Exception e) {
            releaseCallMedia();
            toast("راه‌اندازی میکروفون یا WebRTC ناموفق بود.");
            return false;
        }
    }

    private VlaSupabaseDirectCall.Listener directCallListener(String title) {
        return new VlaSupabaseDirectCall.Listener() {
            @Override public void onIncoming(String callId, String callerId) {
                if (isFinishing() || activeDirectCall == null) return;
                new AlertDialog.Builder(VlaChatActivity.this)
                        .setTitle("تماس صوتی ورودی")
                        .setMessage("از " + title + " تماس داری.")
                        .setCancelable(false)
                        .setNegativeButton("رد تماس", (d, w) -> activeDirectCall.reject(callId, ignored -> { }))
                        .setPositiveButton("پاسخ", (d, w) -> {
                            if (!ensureCallMediaPermission() || !prepareCallMedia()) return;
                            activeDirectCall.configureMedia(callPeerFactory, callAudioTrack);
                            activeDirectCall.accept(callId, callerId, accepted -> {
                                if (accepted.success) showDirectCallControls(title);
                                else toast("پاسخ به تماس ناموفق بود: " + safe(accepted.error));
                            });
                        }).show();
            }
            @Override public void onState(org.webrtc.PeerConnection.IceConnectionState state) {
                if (state == org.webrtc.PeerConnection.IceConnectionState.CONNECTED) {
                    runOnUiThread(() -> toast("تماس برقرار شد."));
                } else if (state == org.webrtc.PeerConnection.IceConnectionState.FAILED) {
                    runOnUiThread(() -> toast("اتصال تماس برقرار نشد؛ شبکه یا TURN را بررسی کن."));
                }
            }
            @Override public void onError(String error) {
                runOnUiThread(() -> toast("خطای تماس: " + safe(error)));
            }
            @Override public void onEnded() {
                runOnUiThread(() -> {
                    dismissCallDialog();
                    activeDirectCall = null;
                    releaseCallMedia();
                    toast("تماس پایان یافت.");
                    if (currentChatId != null && !isFinishing()) {
                        watchDirectIncomingCalls(currentChatId, currentChatTitle);
                    }
                });
            }
        };
    }

    private void watchDirectIncomingCalls(String chatId, String title) {
        stopDirectCallWatcher();
        activeDirectCall = new VlaSupabaseDirectCall(session, chatId, null, null,
                directCallListener(title));
        activeDirectCall.watchIncoming();
    }

    private void stopDirectCallWatcher() {
        if (activeDirectCall != null && !activeDirectCallIsActive()) {
            activeDirectCall.stopWatching();
            activeDirectCall = null;
        }
    }

    private boolean activeDirectCallIsActive() {
        // The manager owns its active state; the activity keeps it while call controls are visible.
        return activeCallDialog != null && activeCallDialog.isShowing();
    }

    private void startDirectAudioCall(String chatId, String title, Button trigger) {
        if (activeDirectCallIsActive()) {
            toast("تماس فعالی داری.");
            return;
        }
        if (!ensureCallMediaPermission() || !prepareCallMedia()) return;
        trigger.setEnabled(false);
        String query = "chat_members?select=user_id&chat_id=eq." + Uri.encode(chatId)
                + "&user_id=neq." + Uri.encode(session.userId) + "&limit=1";
        VlaSupabaseClient.requestRest(query, "GET", null, session, members -> {
            trigger.setEnabled(true);
            if (!members.success) {
                toast("مخاطب تماس پیدا نشد: " + safe(members.error));
                releaseCallMedia();
                return;
            }
            try {
                JSONArray rows = new JSONArray(members.data);
                if (rows.length() != 1) {
                    toast("این گفتگو دقیقاً دو عضو فعال ندارد.");
                    releaseCallMedia();
                    return;
                }
                String remoteId = rows.getJSONObject(0).optString("user_id", "");
                stopDirectCallWatcher();
                activeDirectCall = new VlaSupabaseDirectCall(session, chatId,
                        callPeerFactory, callAudioTrack, directCallListener(title));
                activeDirectCall.startOutgoing(remoteId, started -> {
                    if (started.success) showDirectCallControls(title);
                    else {
                        toast("شروع تماس ناموفق بود: " + safe(started.error));
                        activeDirectCall = null;
                        releaseCallMedia();
                    }
                });
            } catch (Exception e) {
                releaseCallMedia();
                toast("فهرست اعضای گفتگو معتبر نیست.");
            }
        });
    }

    private void showDirectCallControls(String title) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(24, 16, 24, 8);
        panel.addView(text("تماس صوتی در حال اجراست", 16, DARK, true));
        Button mute = button("بی‌صدا کردن میکروفون");
        panel.addView(mute, marginParams());
        mute.setOnClickListener(v -> {
            callMuted = !callMuted;
            if (callAudioTrack != null) callAudioTrack.setEnabled(!callMuted);
            mute.setText(callMuted ? "فعال کردن میکروفون" : "بی‌صدا کردن میکروفون");
        });
        Button end = button("پایان تماس");
        panel.addView(end, marginParams());
        activeCallDialog = new AlertDialog.Builder(this).setTitle(title)
                .setView(panel).setCancelable(false).create();
        end.setOnClickListener(v -> {
            if (activeDirectCall != null) {
                VlaSupabaseDirectCall call = activeDirectCall;
                activeDirectCall = null;
                call.end();
            }
            dismissCallDialog();
            releaseCallMedia();
        });
        activeCallDialog.show();
    }

    private void startGroupVoiceCall(String chatId, String title, Button trigger) {
        if (activeGroupCall != null) {
            toast("همین حالا در یک گفتگوی صوتی هستی.");
            return;
        }
        if (!ensureCallMediaPermission() || !prepareCallMedia()) return;
        trigger.setEnabled(false);
        String query = "calls?select=id&chat_id=eq." + Uri.encode(chatId)
                + "&status=eq.accepted&order=started_at.desc&limit=1";
        VlaSupabaseClient.requestRest(query, "GET", null, session, active -> {
            if (!active.success) {
                trigger.setEnabled(true);
                releaseCallMedia();
                toast("بررسی گفتگوی صوتی فعال ناموفق بود: " + safe(active.error));
                return;
            }
            String activeCallId = null;
            try {
                JSONArray rows = new JSONArray(active.data);
                if (rows.length() > 0) activeCallId = rows.getJSONObject(0).optString("id", null);
            } catch (Exception ignored) { }
            connectGroupVoiceCall(chatId, title, trigger, activeCallId);
        });
    }

    private void connectGroupVoiceCall(String chatId, String title, Button trigger, String activeCallId) {
        try {
            VlaSupabaseGroupCall.Listener listener = new VlaSupabaseGroupCall.Listener() {
                @Override public void onJoined(String callId) { }
                @Override public void onPeerState(String userId,
                        org.webrtc.PeerConnection.IceConnectionState state) { }
                @Override public void onError(String error) {
                    runOnUiThread(() -> toast("خطای گفتگوی صوتی: " + safe(error)));
                }
                @Override public void onEnded() {
                    runOnUiThread(() -> {
                        dismissCallDialog();
                        releaseCallMedia();
                        toast("گفتگوی صوتی پایان یافت.");
                    });
                }
            };
            VlaSupabaseClient.Callback<VlaSupabaseGroupCall> callback = result -> runOnUiThread(() -> {
                trigger.setEnabled(true);
                if (!result.success) {
                    releaseCallMedia();
                    toast("ورود به گفتگوی صوتی ناموفق بود: " + safe(result.error));
                } else {
                    activeGroupCall = result.data;
                    showGroupCallControls(title);
                }
            });
            if (activeCallId == null || activeCallId.isEmpty()) {
                VlaSupabaseGroupCall.start(this, chatId, callPeerFactory, callAudioTrack,
                        VlaIceServers.publicStunServers(), listener, callback);
            } else {
                VlaSupabaseGroupCall.join(this, chatId, activeCallId, callPeerFactory,
                        callAudioTrack, VlaIceServers.publicStunServers(), listener, callback);
            }
        } catch (Exception e) {
            trigger.setEnabled(true);
            releaseCallMedia();
            toast("راه‌اندازی میکروفون یا WebRTC ناموفق بود.");
        }
    }

    private void showGroupCallControls(String title) {
        if (isFinishing() || activeGroupCall == null) return;
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(24, 16, 24, 8);
        TextView state = text("گفتگوی صوتی گروهی فعال است", 16, DARK, true);
        panel.addView(state);
        Button mute = button("بی‌صدا کردن میکروفون");
        panel.addView(mute, marginParams());
        mute.setOnClickListener(v -> {
            callMuted = !callMuted;
            activeGroupCall.setMuted(callMuted);
            mute.setText(callMuted ? "فعال کردن میکروفون" : "بی‌صدا کردن میکروفون");
        });
        Button end = button("پایان گفتگو");
        panel.addView(end, marginParams());
        activeCallDialog = new AlertDialog.Builder(this).setTitle(title)
                .setView(panel).setCancelable(false).create();
        end.setOnClickListener(v -> {
            if (activeGroupCall != null) {
                VlaSupabaseGroupCall call = activeGroupCall;
                activeGroupCall = null;
                call.stop();
            }
            dismissCallDialog();
            releaseCallMedia();
        });
        activeCallDialog.show();
    }

    private void dismissCallDialog() {
        if (activeCallDialog != null) {
            activeCallDialog.dismiss();
            activeCallDialog = null;
        }
    }

    private void releaseCallMedia() {
        callMuted = false;
        if (callAudioTrack != null) {
            callAudioTrack.setEnabled(false);
            callAudioTrack.dispose();
            callAudioTrack = null;
        }
        if (callAudioSource != null) {
            callAudioSource.dispose();
            callAudioSource = null;
        }
        if (callPeerFactory != null) {
            callPeerFactory.dispose();
            callPeerFactory = null;
        }
        if (callAudioModule != null) {
            callAudioModule.release();
            callAudioModule = null;
        }
        activeGroupCall = null;
    }

    @Override
    protected void onDestroy() {
        if (activeDirectCall != null) {
            VlaSupabaseDirectCall direct = activeDirectCall;
            activeDirectCall = null;
            direct.end();
            direct.stopWatching();
        }
        if (activeGroupCall != null) {
            VlaSupabaseGroupCall call = activeGroupCall;
            activeGroupCall = null;
            call.stop();
        }
        dismissCallDialog();
        releaseCallMedia();
        super.onDestroy();
    }

    private void loadMessages(LinearLayout target) {
        final String requestedChatId = currentChatId;
        if (requestedChatId == null || session == null) return;
        VlaChatRepository.loadMessages(session, requestedChatId, 100, result -> {
            if (isFinishing() || !requestedChatId.equals(currentChatId)
                    || target != currentMessagesView) return;
            if (!result.success) {
                if (lastRenderedMessagesSignature == null) {
                    target.removeAllViews();
                    target.addView(text("دریافت پیام‌ها ناموفق بود: " + safe(result.error),
                            14, DARK, false));
                }
                return;
            }
            JSONArray rows = result.data;
            StringBuilder signature = new StringBuilder();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                signature.append(row.optString("id", "")).append('|')
                        .append(row.optString("body", "")).append('|')
                        .append(row.optString("edited_at", "")).append('|')
                        .append(row.optString("deleted_for_everyone_at", "")).append(';');
            }
            String nextSignature = signature.toString();
            if (requestedChatId.equals(lastRenderedChatId)
                    && nextSignature.equals(lastRenderedMessagesSignature)) {
                // A media message row may arrive before its Storage upload and metadata.
                // Recheck attachments during polling without duplicating existing controls.
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject message = rows.optJSONObject(i);
                    if (message != null && !"text".equals(message.optString("message_type", "text"))) {
                        boolean mine = session.userId.equals(message.optString("sender_id", ""));
                        loadMessageAttachments(message.optString("id", ""), target, mine);
                    }
                }
                return;
            }

            target.removeAllViews();
            if (rows.length() == 0) {
                target.addView(text("هنوز پیامی در این گفتگو نیست.", 14, DARK, false));
            } else {
                for (int i = rows.length() - 1; i >= 0; i--) {
                    JSONObject message = rows.optJSONObject(i);
                    if (message == null) continue;
                    boolean mine = session.userId.equals(message.optString("sender_id", ""));
                    if (!mine) {
                        String messageId = message.optString("id", "");
                        if (!messageId.isEmpty()) {
                            VlaChatRepository.markMessageRead(session, messageId, ignored -> { });
                        }
                    }
                    String body = message.optString("body", "");
                    if (!message.isNull("deleted_for_everyone_at")) body = "این پیام حذف شده است";
                    String messageType = message.optString("message_type", "text");
                    TextView bubble = text((mine ? "شما\\n" : "کاربر\\n") + body,
                            15, mine ? Color.WHITE : DARK, false);
                    bubble.setPadding(14, 10, 14, 10);
                    bubble.setBackgroundColor(mine ? PURPLE : Color.WHITE);
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    lp.gravity = mine ? Gravity.RIGHT : Gravity.LEFT;
                    lp.setMargins(4, 5, 4, 2);
                    target.addView(bubble, lp);
                    if (!"text".equals(messageType) && !message.isNull("deleted_for_everyone_at")) {
                        loadMessageAttachments(message.optString("id", ""), target, mine);
                    }
                }
            }
            lastRenderedChatId = requestedChatId;
            lastRenderedMessagesSignature = nextSignature;
            if (currentMessagesScroll != null) {
                currentMessagesScroll.post(() -> currentMessagesScroll.fullScroll(View.FOCUS_DOWN));
            }
        });
    }

    private void showChannelActions(String channelId, String fallbackTitle) {
        VlaChatRepository.loadChatDetails(session, channelId, result -> {
            if (!result.success) {
                toast("اطلاعات کانال دریافت نشد: " + safe(result.error));
                return;
            }
            JSONObject channel = result.data;
            String chatType = channel.optString("chat_type", "group");
            boolean isChannel = "channel".equals(chatType);
            boolean owner = session.userId.equals(channel.optString("created_by", ""));
            String roleQuery = "chat_members?select=role&chat_id=eq." + Uri.encode(channelId)
                    + "&user_id=eq." + Uri.encode(session.userId) + "&limit=1";
            VlaSupabaseClient.requestRest(roleQuery, "GET", null, session, membership -> {
                String role = "";
                try {
                    JSONArray rows = new JSONArray(membership.data == null ? "[]" : membership.data);
                    if (membership.success && rows.length() > 0) role = rows.getJSONObject(0).optString("role", "");
                } catch (Exception ignored) { }
                boolean manager = owner || "owner".equals(role) || "admin".equals(role);
                java.util.ArrayList<String> actions = new java.util.ArrayList<>();
                actions.add(isChannel ? "اطلاعات کانال" : "اطلاعات گروه");
                actions.add(isChannel ? "دیدن اعضای کانال" : "دیدن اعضای گروه");
                if (manager) actions.add(isChannel ? "افزودن عضو به کانال" : "افزودن عضو به گروه");
                if (manager) actions.add(isChannel ? "ویرایش کانال" : "ویرایش گروه");
                String[] labels = actions.toArray(new String[0]);
                new AlertDialog.Builder(this).setTitle(channel.optString("title", fallbackTitle))
                        .setItems(labels, (dialog, which) -> {
                            String selected = labels[which];
                            if (selected.startsWith("اطلاعات")) {
                                String visibility = "public".equals(channel.optString("visibility", "private"))
                                        ? "عمومی" : "خصوصی";
                                String description = channel.optString("description", "");
                                new AlertDialog.Builder(this).setTitle(channel.optString("title", fallbackTitle))
                                        .setMessage((isChannel ? "کانال " : "گروه ") + visibility + "\\n\\n"
                                                + (description.isEmpty() ? "بدون توضیحات" : description))
                                        .setPositiveButton("باشه", null).show();
                            } else if (selected.startsWith("دیدن اعضا")) {
                                showChannelMembers(channelId);
                            } else if (selected.startsWith("افزودن عضو")) {
                                showAddChannelMember(channelId);
                            } else if (selected.startsWith("ویرایش")) {
                                if (isChannel) showEditChannel(channelId, channel);
                                else showEditGroup(channelId, channel);
                            }
                        }).setNegativeButton("بستن", null).show();
            });
        });
    }

    private void showChannelMembers(String channelId) {
        VlaSupabaseChannels.loadChannelMembers(channelId, session, result -> {
            if (!result.success) {
                toast("دریافت اعضا ناموفق بود: " + safe(result.error));
                return;
            }
            JSONArray rows = result.data;
            String[] labels = new String[rows.length()];
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                JSONObject profile = row == null ? null : row.optJSONObject("profiles");
                String name = profile == null ? "" : profile.optString("display_name", "");
                if (name.isEmpty() && profile != null) name = profile.optString("username", "");
                if (name.isEmpty()) name = "کاربر سوپابیس";
                String role = row == null ? "member" : row.optString("role", "member");
                labels[i] = name + ("owner".equals(role) ? " · مالک" :
                        "admin".equals(role) ? " · مدیر" : "");
            }
            new AlertDialog.Builder(this).setTitle("اعضای کانال (" + rows.length() + ")")
                    .setItems(labels, null).setPositiveButton("باشه", null).show();
        });
    }

    private void showAddChannelMember(String channelId) {
        EditText search = field("نام نمایشی یا نام کاربری");
        new AlertDialog.Builder(this).setTitle("جست‌وجوی کاربران سوپابیس")
                .setView(search).setNegativeButton("لغو", null)
                .setPositiveButton("جست‌وجو", (dialog, which) -> {
                    String term = search.getText().toString().trim();
                    if (term.isEmpty()) {
                        toast("عبارت جست‌وجو را وارد کن");
                        return;
                    }
                    VlaSupabaseChannels.searchProfiles(term, 30, session, result -> {
                        if (!result.success) {
                            toast("جست‌وجوی کاربران ناموفق بود: " + safe(result.error));
                            return;
                        }
                        JSONArray users = result.data;
                        if (users.length() == 0) {
                            toast("کاربری در سوپابیس پیدا نشد");
                            return;
                        }
                        String[] labels = new String[users.length()];
                        for (int i = 0; i < users.length(); i++) {
                            JSONObject user = users.optJSONObject(i);
                            String name = user == null ? "" : user.optString("display_name", "");
                            String username = user == null ? "" : user.optString("username", "");
                            labels[i] = (name.isEmpty() ? "کاربر" : name)
                                    + (username.isEmpty() ? "" : "  @" + username);
                        }
                        new AlertDialog.Builder(this).setTitle("انتخاب عضو")
                                .setItems(labels, (d, index) -> {
                                    JSONObject selected = users.optJSONObject(index);
                                    if (selected == null) return;
                                    String userId = selected.optString("id", "");
                                    VlaSupabaseChannels.addChannelMember(channelId, userId, session, added -> {
                                        if (added.success) {
                                            toast("عضو به کانال اضافه شد");
                                        } else {
                                            toast("افزودن عضو ناموفق بود: " + safe(added.error));
                                        }
                                    });
                                }).setNegativeButton("بستن", null).show();
                    });
                }).show();
    }

    private void showEditGroup(String chatId, JSONObject chat) {
        EditText title = field("نام گروه");
        title.setText(chat.optString("title", ""));
        EditText description = field("توضیحات گروه");
        description.setText(chat.optString("description", ""));
        LinearLayout fields = new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(24, 12, 24, 4);
        fields.addView(title);
        fields.addView(description);
        new AlertDialog.Builder(this).setTitle("ویرایش گروه")
                .setView(fields).setNegativeButton("لغو", null)
                .setPositiveButton("ذخیره", (dialog, which) -> {
                    String name = title.getText().toString().trim();
                    String about = description.getText().toString().trim();
                    if (name.isEmpty() || name.length() > 100 || about.length() > 500) {
                        toast("نام گروه یا توضیحات معتبر نیست");
                        return;
                    }
                    try {
                        JSONObject patch = new JSONObject();
                        patch.put("title", name);
                        patch.put("description", about);
                        VlaSupabaseClient.requestRest("chats?id=eq." + Uri.encode(chatId)
                                + "&chat_type=eq.group", "PATCH", patch, session, saved -> {
                            if (saved.success) {
                                toast("اطلاعات گروه ذخیره شد");
                                openChat(chatId, name);
                            } else toast("ویرایش گروه ناموفق بود: " + safe(saved.error));
                        });
                    } catch (Exception e) {
                        toast("آماده‌سازی ویرایش گروه ناموفق بود");
                    }
                }).show();
    }

    private void showEditChannel(String channelId, JSONObject channel) {
        EditText title = field("نام کانال");
        title.setText(channel.optString("title", ""));
        EditText description = field("توضیحات");
        description.setText(channel.optString("description", ""));
        android.widget.CheckBox isPublic = new android.widget.CheckBox(this);
        isPublic.setText("کانال عمومی و قابل جست‌وجو");
        isPublic.setTextColor(DARK);
        isPublic.setChecked("public".equals(channel.optString("visibility", "private")));
        LinearLayout fields = new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(24, 12, 24, 4);
        fields.addView(title);
        fields.addView(description);
        fields.addView(isPublic);
        new AlertDialog.Builder(this).setTitle("ویرایش کانال")
                .setView(fields).setNegativeButton("لغو", null)
                .setPositiveButton("ذخیره", (dialog, which) ->
                        VlaSupabaseChannels.updateChannel(channelId, title.getText().toString(),
                                description.getText().toString(),
                                isPublic.isChecked() ? "public" : "private", session, saved -> {
                                    if (saved.success) {
                                        toast("اطلاعات کانال ذخیره شد");
                                        openChat(channelId, title.getText().toString().trim());
                                    } else {
                                        toast("ویرایش کانال ناموفق بود: " + safe(saved.error));
                                    }
                                })).show();
    }

    private void loadMessageAttachments(String messageId, LinearLayout target, boolean mine) {
        if (messageId == null || messageId.isEmpty()) return;
        VlaChatRepository.loadAttachments(session, messageId, result -> {
            if (!result.success || target != currentMessagesView) return;
            JSONArray files = result.data;
            for (int i = 0; i < files.length(); i++) {
                JSONObject file = files.optJSONObject(i);
                if (file == null) continue;
                String objectPath = file.optString("object_path", "");
                String fileName = file.optString("file_name", "رسانه");
                String mediaType = file.optString("media_type", "file");
                if (objectPath.isEmpty()) continue;
                boolean alreadyShown = false;
                for (int child = 0; child < target.getChildCount(); child++) {
                    View existing = target.getChildAt(child);
                    if (existing.getTag() != null && objectPath.equals(existing.getTag())) {
                        alreadyShown = true;
                        break;
                    }
                }
                if (alreadyShown) continue;

                if ("image".equals(mediaType)) {
                    ImageView preview = new ImageView(this);
                    preview.setTag(objectPath);
                    preview.setAdjustViewBounds(true);
                    preview.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    preview.setBackgroundColor(Color.WHITE);
                    LinearLayout.LayoutParams imageParams = new LinearLayout.LayoutParams(
                            Math.round(getResources().getDisplayMetrics().density * 240),
                            Math.round(getResources().getDisplayMetrics().density * 190));
                    imageParams.gravity = mine ? Gravity.RIGHT : Gravity.LEFT;
                    imageParams.setMargins(4, 2, 4, 10);
                    target.addView(preview, imageParams);
                    VlaSupabaseMessaging.getMediaUrl(objectPath, session, url -> {
                        if (!url.success || url.data == null || target != currentMessagesView) {
                            preview.setContentDescription("بارگذاری تصویر ناموفق بود");
                            return;
                        }
                        preview.setOnClickListener(v -> openSupabaseMedia(url.data));
                        new Thread(() -> {
                            android.graphics.Bitmap bitmap = null;
                            HttpURLConnection connection = null;
                            try {
                                connection = (HttpURLConnection) new URL(url.data).openConnection();
                                connection.setConnectTimeout(12000);
                                connection.setReadTimeout(15000);
                                connection.setInstanceFollowRedirects(true);
                                try (java.io.InputStream stream = connection.getInputStream();
                                     ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                                    byte[] buffer = new byte[8192];
                                    int count;
                                    while ((count = stream.read(buffer)) != -1) {
                                        if (bytes.size() + count > 8 * 1024 * 1024) {
                                            throw new Exception("Image is too large to preview");
                                        }
                                        bytes.write(buffer, 0, count);
                                    }
                                    byte[] data = bytes.toByteArray();
                                    android.graphics.BitmapFactory.Options bounds =
                                            new android.graphics.BitmapFactory.Options();
                                    bounds.inJustDecodeBounds = true;
                                    android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
                                    int sample = 1;
                                    while (bounds.outWidth / sample > 900 || bounds.outHeight / sample > 900) {
                                        sample *= 2;
                                    }
                                    android.graphics.BitmapFactory.Options options =
                                            new android.graphics.BitmapFactory.Options();
                                    options.inSampleSize = sample;
                                    bitmap = android.graphics.BitmapFactory.decodeByteArray(
                                            data, 0, data.length, options);
                                }
                            } catch (Exception ignored) {
                            } finally {
                                if (connection != null) connection.disconnect();
                            }
                            final android.graphics.Bitmap loaded = bitmap;
                            runOnUiThread(() -> {
                                if (loaded != null && target == currentMessagesView
                                        && objectPath.equals(preview.getTag())) {
                                    preview.setImageBitmap(loaded);
                                } else if (loaded == null) {
                                    preview.setContentDescription("تصویر قابل نمایش نیست");
                                }
                            });
                        }).start();
                    });
                } else {
                    Button open = button(("video".equals(mediaType) ? "▶ " :
                            "audio".equals(mediaType) ? "♫ " : "📎 ") + fileName + " · مشاهده");
                    open.setTag(objectPath);
                    open.setTextColor(mine ? Color.WHITE : PURPLE);
                    open.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                            mine ? Color.rgb(91, 40, 190) : Color.WHITE));
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    lp.gravity = mine ? Gravity.RIGHT : Gravity.LEFT;
                    lp.setMargins(4, 0, 4, 8);
                    target.addView(open, lp);
                    open.setOnClickListener(v -> {
                        open.setEnabled(false);
                        VlaSupabaseMessaging.getMediaUrl(objectPath, session, url -> {
                            open.setEnabled(true);
                            if (!url.success || url.data == null) {
                                toast("دریافت رسانه ناموفق بود: " + safe(url.error));
                                return;
                            }
                            openSupabaseMedia(url.data);
                        });
                    });
                }
            }
        });
    }

    private void openSupabaseMedia(String mediaUrl) {
        try {
            Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(mediaUrl));
            startActivity(view);
        } catch (Exception e) {
            toast("برنامه‌ای برای بازکردن این فایل پیدا نشد.");
        }
    }

    /**
     * Subscribe to Supabase Realtime for message and attachment changes.
     * A slower REST refresh remains as a recovery path for dropped connections.
     */
    private void startMessageSync() {
        stopMessageSync();
        if (session != null && currentChatId != null) {
            final String subscribedChatId = currentChatId;
            messageRealtime = new VlaSupabaseRealtime(session, subscribedChatId,
                    new VlaSupabaseRealtime.Listener() {
                        @Override
                        public void onChange() {
                            runOnUiThread(() -> {
                                if (!isFinishing() && subscribedChatId.equals(currentChatId)
                                        && currentMessagesView != null) {
                                    loadMessages(currentMessagesView);
                                }
                            });
                        }

                        @Override
                        public void onConnectionState(boolean connected) {
                            runOnUiThread(() -> {
                                if (subscribedChatId.equals(currentChatId)) {
                                    realtimeConnected = connected;
                                }
                            });
                        }
                    });
            messageRealtime.start();
            // Initial catch-up, then periodic recovery if a WebSocket event is missed.
            syncHandler.postDelayed(messageSyncTask, 5000);
        }
    }

    private void stopMessageSync() {
        syncHandler.removeCallbacks(messageSyncTask);
        realtimeConnected = false;
        if (messageRealtime != null) {
            messageRealtime.stop();
            messageRealtime = null;
        }
    }

    private void showNotifications() {
        VlaChatRepository.loadNotifications(session, 50, result -> {
            if (!result.success) {
                toast("دریافت اعلان‌ها ناموفق بود: " + safe(result.error));
                return;
            }
            JSONArray rows = result.data;
            if (rows.length() == 0) {
                new AlertDialog.Builder(this).setTitle("اعلان‌ها")
                        .setMessage("اعلان جدیدی وجود ندارد.")
                        .setPositiveButton("باشه", null).show();
                return;
            }
            String[] labels = new String[rows.length()];
            String[] ids = new String[rows.length()];
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) row = new JSONObject();
                ids[i] = row.optString("id", "");
                labels[i] = row.optString("notification_type", "اعلان")
                        + (row.isNull("read_at") ? "  •  جدید" : "");
            }
            new AlertDialog.Builder(this).setTitle("اعلان‌ها")
                    .setItems(labels, (dialog, which) -> {
                        if (ids[which] != null && !ids[which].isEmpty()) {
                            VlaChatRepository.markNotificationRead(session, ids[which], ignored -> { });
                        }
                    }).setPositiveButton("بستن", null).show();
        });
    }

    private void pickAttachment() {
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.setType("*/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        startActivityForResult(Intent.createChooser(intent, "انتخاب فایل"), PICK_ATTACHMENT);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PICK_ATTACHMENT || resultCode != RESULT_OK || data == null
                || data.getData() == null || currentChatId == null) return;
        Uri uri = data.getData();
        try (InputStream input = getContentResolver().openInputStream(uri);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            if (input == null) throw new Exception("فایل قابل خواندن نیست");
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > 20 * 1024 * 1024) {
                    throw new Exception("حداکثر حجم فایل ۲۰ مگابایت است");
                }
                output.write(buffer, 0, count);
            }
            String mime = getContentResolver().getType(uri);
            if (mime == null) mime = "application/octet-stream";
            String type = mime.startsWith("image/") ? "image"
                    : mime.startsWith("video/") ? "video"
                    : mime.startsWith("audio/") ? "audio" : "file";
            String name = uri.getLastPathSegment();
            VlaChatRepository.sendAttachment(session, currentChatId, output.toByteArray(),
                    name == null ? "attachment" : name, mime, type, result -> {
                        if (result.success) {
                            toast("فایل در سوپابیس ارسال شد");
                            if (currentMessagesView != null) loadMessages(currentMessagesView);
                        } else {
                            toast("ارسال فایل ناموفق بود: " + safe(result.error));
                        }
                    });
        } catch (Exception e) {
            toast("خواندن فایل ناموفق بود: " + safe(e.getMessage()));
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (session != null) {
            VlaChatRepository.setPresence(session, true, ignored -> { });
            if (currentChatId != null && currentMessagesView != null) startMessageSync();
        }
    }

    @Override
    protected void onStop() {
        stopMessageSync();
        if (session != null) VlaChatRepository.setPresence(session, false, ignored -> { });
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        stopMessageSync();
        super.onDestroy();
    }

    private void buildBase() {
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(16, 12, 16, 16);
        root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
    }

    private LinearLayout addHeader(String title) {
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(4, 8, 4, 14);
        TextView label = text(title, 21, PURPLE, true);
        header.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
        content.addView(header);
        return header;
    }

    private void addText(String value) {
        TextView label = text(value, 14, DARK, false);
        label.setPadding(2, 12, 2, 4);
        content.addView(label);
    }

    private EditText field(String hint) {
        EditText edit = new EditText(this);
        edit.setSingleLine(false);
        edit.setHint(hint);
        edit.setTextSize(15);
        edit.setTextColor(DARK);
        edit.setHintTextColor(Color.GRAY);
        edit.setPadding(12, 10, 12, 10);
        edit.setBackgroundColor(Color.WHITE);
        return edit;
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    private Button button(String value) {
        Button button = new Button(this);
        button.setText(value);
        button.setTextColor(Color.WHITE);
        button.setAllCaps(false);
        button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(PURPLE));
        return button;
    }

    private LinearLayout.LayoutParams marginParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, 6, 0, 6);
        return lp;
    }

    private LinearLayout.LayoutParams wrapParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins(4, 0, 4, 0);
        return lp;
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private String safe(String value) {
        return value == null || value.isEmpty() ? "خطای نامشخص" : value;
    }

    @Override
    public void onBackPressed() {
        if (currentChatId != null) {
            showChats();
        } else {
            super.onBackPressed();
        }
    }
}
