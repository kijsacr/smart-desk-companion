pragma ComponentBehavior: Bound

import QtQuick
import QtQuick.Layouts
import Caelestia.Config
import qs.components
import qs.services

Item {
    id: root

    property bool paneActive: true

    // Fixed dimensions matching PhoneTasksTab so switching tabs never resizes the dashboard.
    implicitWidth: 840
    implicitHeight: 420

    RowLayout {
        anchors.fill: parent
        anchors.margins: Tokens.padding.medium
        spacing: Tokens.spacing.medium

        // Left pane (~55%): Phone Notifications (Firebase REST)
        NotificationsPane {
            Layout.fillHeight: true
            Layout.fillWidth: true
            Layout.preferredWidth: 55
            paneActive: root.paneActive && root.visible
        }

        // Subtle vertical divider
        StyledRect {
            Layout.fillHeight: true
            Layout.topMargin: Tokens.padding.small
            Layout.bottomMargin: Tokens.padding.small
            implicitWidth: 1
            color: Colours.palette.m3outlineVariant
            opacity: 0.65
        }

        // Right pane (~45%): Clipboard Dock (Tailscale Hub on 127.0.0.1)
        ClipboardPane {
            Layout.fillHeight: true
            Layout.fillWidth: true
            Layout.preferredWidth: 45
            paneActive: root.paneActive && root.visible
        }
    }
}
