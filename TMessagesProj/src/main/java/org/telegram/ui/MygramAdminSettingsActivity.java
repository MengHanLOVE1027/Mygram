package org.telegram.ui;

import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.view.View;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.R;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.util.ArrayList;

import tw.nekomimi.privatechat.PrivateRepo;
import tw.nekomimi.privatechat.PrivateSession;
import tw.nekomimi.privatechat.net.PrivateAuditConfig;
import tw.nekomimi.privatechat.net.PrivateUser;

/** Admin-only settings for controlling whether admins may view Mygram chat history. */
public class MygramAdminSettingsActivity extends UniversalFragment {
    private static final int ID_RELOAD = 1;
    private static final int ID_VIEW_ALL = 2;
    private static final int ID_VIEW_DM = 3;
    private static final int ID_VIEW_GROUPS = 4;
    private static final int ID_VIEW_DELETED = 5;

    private PrivateAuditConfig config;
    private boolean loading;
    private String loadError;
    private boolean saving;

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    public boolean onFragmentCreate() {
        boolean result = super.onFragmentCreate();
        loadConfig();
        return result;
    }

    @Override
    public View createView(Context context) {
        setHasOwnBackground(true);
        fragmentView = super.createView(context);
        listView.setSections();
        listView.setSectionsDrawBackground(true);
        return fragmentView;
    }

    @Override
    protected RecyclerListView getListViewForSimpleGlass() {
        return listView;
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Override
    protected CharSequence getTitle() {
        return getString(R.string.MygramAdminSettings);
    }

    private static PrivateUser currentUser() {
        try {
            return PrivateSession.INSTANCE.user(ApplicationLoader.applicationContext);
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static boolean isSuperAdmin() {
        PrivateUser user = currentUser();
        return user != null && user.isSuperAdmin();
    }

    private boolean canEdit() {
        return isSuperAdmin() && !saving;
    }

    private void loadConfig() {
        if (loading) return;
        loading = true;
        loadError = null;
        refreshList();
        PrivateRepo.INSTANCE.getIo().execute(() -> {
            try {
                PrivateAuditConfig loaded = PrivateRepo.INSTANCE.client(ApplicationLoader.applicationContext).getAuditConfig();
                AndroidUtilities.runOnUIThread(() -> {
                    loading = false;
                    config = loaded;
                    refreshList();
                });
            } catch (Throwable t) {
                String message = PrivateRepo.INSTANCE.errorText(t);
                AndroidUtilities.runOnUIThread(() -> {
                    loading = false;
                    loadError = message;
                    refreshList();
                });
            }
        });
    }

    private void saveConfig(PrivateAuditConfig next) {
        if (saving || config == null) return;
        final PrivateAuditConfig previous = config;
        saving = true;
        config = next;
        refreshList();
        PrivateRepo.INSTANCE.getIo().execute(() -> {
            try {
                PrivateAuditConfig updated = PrivateRepo.INSTANCE.client(ApplicationLoader.applicationContext).updateAuditConfig(next);
                AndroidUtilities.runOnUIThread(() -> {
                    saving = false;
                    config = updated;
                    refreshList();
                    Toast.makeText(ApplicationLoader.applicationContext, R.string.MygramAdminSaved, Toast.LENGTH_SHORT).show();
                });
            } catch (Throwable t) {
                String message = PrivateRepo.INSTANCE.errorText(t);
                AndroidUtilities.runOnUIThread(() -> {
                    saving = false;
                    config = previous;
                    refreshList();
                    String text = String.format(getString(R.string.MygramAdminSaveFailed), message);
                    Toast.makeText(ApplicationLoader.applicationContext, text, Toast.LENGTH_SHORT).show();
                });
            }
        });
    }

    private PrivateAuditConfig withFlags(boolean deleted, boolean dm, boolean groups) {
        return new PrivateAuditConfig(
                deleted,
                dm,
                groups,
                config.getDeleteKeepOriginal(),
                config.getEditHistoryPublic(),
                config.getUpdatedAt()
        );
    }

    private void refreshList() {
        if (listView != null && listView.adapter != null) {
            listView.adapter.update(true);
        }
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        if (config == null) {
            items.add(UItem.asHeader(getString(R.string.MygramAdminAccess)));
            if (loading) {
                items.add(UItem.asButton(ID_RELOAD, getString(R.string.MygramAdminLoading)).setEnabled(false));
            } else {
                items.add(UItem.asButton(ID_RELOAD, getString(R.string.MygramAdminLoadFailed)));
                if (loadError != null && !loadError.isEmpty()) {
                    items.add(UItem.asShadow(loadError));
                }
            }
            items.add(UItem.asShadow(null));
            return;
        }

        final boolean all = config.getAdminViewDm() && config.getAdminViewGroupChats() && config.getAdminViewDeleted();
        final boolean editable = canEdit();

        items.add(UItem.asHeader(getString(R.string.MygramAdminAccess)));
        items.add(UItem.asSwitchNoIcon(ID_VIEW_ALL, getString(R.string.MygramAdminViewAll)).setChecked(all).setEnabled(editable));
        items.add(UItem.asShadow(getString(R.string.MygramAdminViewAllInfo)));
        items.add(UItem.asSwitchNoIcon(ID_VIEW_DM, getString(R.string.MygramAdminViewDm)).setChecked(config.getAdminViewDm()).setEnabled(editable));
        items.add(UItem.asSwitchNoIcon(ID_VIEW_GROUPS, getString(R.string.MygramAdminViewGroups)).setChecked(config.getAdminViewGroupChats()).setEnabled(editable));
        items.add(UItem.asSwitchNoIcon(ID_VIEW_DELETED, getString(R.string.MygramAdminViewDeleted)).setChecked(config.getAdminViewDeleted()).setEnabled(editable));
        items.add(UItem.asShadow(isSuperAdmin() ? null : getString(R.string.MygramAdminSuperOnly)));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_RELOAD) {
            if (!loading) loadConfig();
            return;
        }
        if (config == null || saving) return;
        if (!isSuperAdmin()) {
            Toast.makeText(ApplicationLoader.applicationContext, R.string.MygramAdminSuperOnly, Toast.LENGTH_SHORT).show();
            return;
        }

        PrivateAuditConfig next = null;
        switch (item.id) {
            case ID_VIEW_ALL: {
                boolean value = !(config.getAdminViewDm() && config.getAdminViewGroupChats() && config.getAdminViewDeleted());
                next = withFlags(value, value, value);
                break;
            }
            case ID_VIEW_DM:
                next = withFlags(config.getAdminViewDeleted(), !config.getAdminViewDm(), config.getAdminViewGroupChats());
                break;
            case ID_VIEW_GROUPS:
                next = withFlags(config.getAdminViewDeleted(), config.getAdminViewDm(), !config.getAdminViewGroupChats());
                break;
            case ID_VIEW_DELETED:
                next = withFlags(!config.getAdminViewDeleted(), config.getAdminViewDm(), config.getAdminViewGroupChats());
                break;
        }
        if (next != null) {
            saveConfig(next);
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}