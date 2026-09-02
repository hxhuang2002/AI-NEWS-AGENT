(() => {
  const tabs = document.querySelectorAll('[data-category-tab]');
  const popup = document.querySelector('[data-refresh-recommendation-popup]');

  const closePopup = () => {
    if (!popup || popup.hidden) return;
    popup.hidden = true;
    document.body.classList.remove('recommendation-popup-open');
  };

  if (popup) {
    popup.hidden = false;
    document.body.classList.add('recommendation-popup-open');
    const dialog = popup.querySelector('[role="dialog"]');
    if (dialog) dialog.focus();
    popup.querySelectorAll('[data-recommendation-popup-close]').forEach(button =>
      button.addEventListener('click', closePopup));
    popup.addEventListener('click', event => {
      if (event.target === popup) closePopup();
    });
    document.addEventListener('keydown', event => {
      if (event.key === 'Escape') closePopup();
    });
  }

  if (!tabs.length) return;

  const showLoading = (tab, message) => {
    tabs.forEach(item => item.classList.remove('pending'));
    tab.classList.add('pending');
    const note = document.querySelector('[data-feed-loading]');
    if (note) {
      note.hidden = false;
      note.textContent = message;
    }
  };

  tabs.forEach(tab => {
    tab.addEventListener('click', event => {
      if (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey || event.button !== 0) return;
      if (tab.classList.contains('active')) {
        event.preventDefault();
        return;
      }
      showLoading(tab, `正在切换到“${tab.textContent.trim()}”…`);
    });

    tab.addEventListener('dblclick', event => {
      if (!tab.classList.contains('active')) return;
      event.preventDefault();
      const refreshUrl = tab.dataset.refreshUrl;
      if (refreshUrl) {
        showLoading(tab, `正在刷新“${tab.textContent.trim()}”…`);
        window.location.assign(refreshUrl);
      }
    });
  });
})();
