'use strict';

const templateNavigation = (() => {
  const query = new URLSearchParams(location.search);
  const report = query.get('returnReport');
  const agent = new URL('/report-agent/', location.origin);
  const back = document.getElementById('return-agent');
  if (report) {
    agent.searchParams.set('id', report);
    agent.searchParams.set('view', 'plan');
    back.textContent = '返回报告方案';
    back.href = agent.pathname + agent.search;
  }
  for (const link of document.querySelectorAll('[data-library-link]')) {
    const destination = new URL(link.href);
    if (query.get('from') === 'report-agent') destination.searchParams.set('from', 'report-agent');
    if (report) destination.searchParams.set('returnReport', report);
    link.href = destination.pathname + destination.search;
  }
  return {
    select(key, id) {
      const apply = document.getElementById('apply-template');
      apply.hidden = !id;
      if (!id) { apply.removeAttribute('href'); return; }
      const destination = new URL(agent);
      destination.searchParams.set(key, id);
      apply.href = destination.pathname + destination.search;
      apply.onclick = event => {
        if (!event.defaultPrevented && !event.metaKey && !event.ctrlKey && !event.shiftKey && !event.altKey)
          sessionStorage.setItem('report-agent-apply', destination.pathname + destination.search);
      };
    }
  };
})();
