# Manual installation only

The shared updater checks release metadata and downloads and verifies APKs. Installation is initiated explicitly by the user through Android's package installer and remains subject to each host's install guard. The former Shizuku automatic installation, scheduled job and notification capability have been removed. Legacy host guard APIs are temporarily retained as disabled compatibility stubs; they cannot schedule, download or install updates. Existing automatic-install consent and the legacy job are cleared when the controller initializes.
