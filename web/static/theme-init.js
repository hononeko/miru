(function () {
	try {
		var stored = localStorage.getItem('miru-theme');
		var mode = stored === 'light' || stored === 'dark' || stored === 'system' ? stored : 'system';
		var prefersDark =
			window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches;
		var prefersLight =
			window.matchMedia && window.matchMedia('(prefers-color-scheme: light)').matches;
		var isDark =
			mode === 'dark' || (mode === 'system' && (prefersDark || !prefersLight));
		document.documentElement.classList.toggle('dark', isDark);
		var csMeta = document.querySelector('meta[name="color-scheme"]');
		if (csMeta) csMeta.setAttribute('content', mode === 'system' ? 'light dark' : mode);
		var tcMeta = document.querySelector('meta[name="theme-color"]');
		if (tcMeta) tcMeta.setAttribute('content', isDark ? '#030705' : '#F5F7F5');
		var rawPrefs = localStorage.getItem('miru-user-preferences');
		if (rawPrefs) {
			var parsedPrefs = JSON.parse(rawPrefs);
			var motion = parsedPrefs && parsedPrefs.motionPreference;
			if (motion === 'full' || motion === 'reduced') {
				document.documentElement.dataset.motion = motion;
			}
		}
		if (localStorage.getItem('miru-sidebar-collapsed') === 'true') {
			document.documentElement.dataset.sidebarCollapsed = 'true';
		}
	} catch {
		document.documentElement.classList.add('dark');
	}
})();
