'use strict';
(() => {
  const root = document.getElementById('app');
  const S = {
    me: null,
    wording: localStorage.getItem('sp.wording') !== 'off',
    open: {},        // desk groups shown in full
    drafts: {},      // answers being typed, by case and field
    bringIn: false,
    flash: null,     // one message to show on the next paint
    recheck: {},     // recheck results, by case
    forecastTo: null,
  };
  let gen = 0, timer = null, lastSig = '', current = null;

  /* ---------- small helpers ---------- */

  function h(tag, attrs, ...kids) {
    const e = document.createElement(tag);
    for (const [k, v] of Object.entries(attrs || {})) {
      if (v === null || v === undefined || v === false) continue;
      if (k === 'class') e.className = v;
      else if (k.startsWith('on')) e.addEventListener(k.slice(2), v);
      else if (k === 'value') e.value = v;
      else if (v === true) e.setAttribute(k, '');
      else e.setAttribute(k, v);
    }
    for (const k of kids.flat(Infinity)) {
      if (k === null || k === undefined || k === false) continue;
      e.append(k instanceof Node ? k : document.createTextNode(String(k)));
    }
    return e;
  }
  const mono = (t, cls) => h('span', { class: 'mono' + (cls ? ' ' + cls : '') }, t);
  // SP-XSD is this system's own name for "the file does not follow the invoice format".
  function rule(id) { return id === 'SP-XSD' ? 'invoice format' : id; }
  function rules(ids, sep) { return (ids || []).map(rule).join(sep); }
  const plural = (n, one, many) => n + ' ' + (n === 1 ? one : many || one + 's');

  async function api(path, body) {
    const opt = body === undefined ? {} : {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
    };
    let r;
    try { r = await fetch(path, opt); } catch (e) { throw new Error('The service is not answering. Is it still running?'); }
    let j = null;
    try { j = await r.json(); } catch (e) { /* no body */ }
    if (r.status === 401) { S.me = null; const err = new Error('Sign in first.'); err.signin = true; throw err; }
    if (!r.ok) throw new Error((j && j.error) || 'The service answered with an error (' + r.status + ').');
    return j;
  }
  const base = () => '/api/t/' + encodeURIComponent(S.me.tenant);

  function when(iso) {
    if (!iso) return '';
    const d = new Date(iso);
    if (isNaN(d)) return iso;
    return d.toLocaleString('en-GB', { day: 'numeric', month: 'short', year: 'numeric', hour: '2-digit', minute: '2-digit' });
  }
  function clock(iso) {
    const d = new Date(iso);
    return isNaN(d) ? '' : d.toLocaleTimeString('en-GB', { hour: '2-digit', minute: '2-digit', second: '2-digit' });
  }
  function money(usd) {
    if (!usd) return 'no model cost';
    return '$' + Number(usd).toFixed(4);
  }
  const PACKS = { 'pint-ae': 'UAE · PINT AE', 'peppol-bis3': 'Europe · Peppol BIS Billing 3' };
  const packName = (id, version) => (PACKS[id] || id) + (version ? ' ' + version : '');

  /* ---------- plain names for places in an invoice ---------- */

  const PART = {
    Invoice: '', CreditNote: '', Party: '', PartyTaxScheme: '', PartyLegalEntity: '', PartyIdentification: '', PartyName: '',
    Country: '', TaxCategory: '', ClassifiedTaxCategory: '', InvoiceDocumentReference: '', FinancialInstitutionBranch: '',
    AccountingSupplierParty: 'Seller', AccountingCustomerParty: 'Buyer', PayeeParty: 'Payee',
    TaxRepresentativeParty: 'Tax representative', Delivery: 'Delivery', DeliveryLocation: 'delivery place',
    InvoiceLine: 'Line', CreditNoteLine: 'Line', TaxTotal: 'Tax total', TaxSubtotal: 'tax breakdown',
    LegalMonetaryTotal: 'Totals', PaymentMeans: 'Payment', PaymentTerms: 'Payment terms', PayeeFinancialAccount: 'bank account',
    AllowanceCharge: 'Allowance or charge', TaxExchangeRate: 'Tax exchange rate', InvoicePeriod: 'Invoice period',
    OrderReference: 'Order reference', BillingReference: 'Earlier invoice', ContractDocumentReference: 'Contract',
    AdditionalDocumentReference: 'Supporting document', DespatchDocumentReference: 'Despatch note',
    Item: 'item', Price: 'price', PostalAddress: 'address', Address: 'address', TaxScheme: 'tax scheme', Contact: 'contact',
    CommodityClassification: 'classification', AdditionalItemProperty: 'item property', SellersItemIdentification: 'seller item number',
  };
  const REPEATS = new Set(['InvoiceLine', 'CreditNoteLine', 'TaxSubtotal', 'AllowanceCharge', 'AdditionalDocumentReference', 'TaxTotal']);
  const PAIR = {
    'PartyTaxScheme/CompanyID': 'tax registration number', 'PartyLegalEntity/CompanyID': 'legal registration number',
    'PartyLegalEntity/RegistrationName': 'legal name', 'PartyIdentification/ID': 'identifier', 'PartyName/Name': 'trading name',
    'Country/IdentificationCode': 'country', 'TaxCategory/ID': 'tax category', 'ClassifiedTaxCategory/ID': 'tax category',
    'TaxCategory/Percent': 'tax rate', 'ClassifiedTaxCategory/Percent': 'tax rate', 'TaxScheme/ID': 'tax scheme',
    'Invoice/ID': 'Invoice number', 'CreditNote/ID': 'Credit note number', 'InvoiceLine/ID': 'line number',
    'CreditNoteLine/ID': 'line number', 'PayeeFinancialAccount/ID': 'bank account number', 'OrderReference/ID': 'Order reference',
    'InvoiceDocumentReference/ID': 'number', 'Item/Name': 'item name', 'SellersItemIdentification/ID': 'seller item number',
  };
  const WORD = {
    EndpointID: 'electronic address', CustomizationID: 'Specification identifier', ProfileID: 'Business process',
    ProfileExecutionID: 'Transaction type flags', IssueDate: 'Issue date', DueDate: 'Due date', TaxPointDate: 'Tax point date',
    InvoiceTypeCode: 'Invoice type code', CreditNoteTypeCode: 'Credit note type code', DocumentCurrencyCode: 'Invoice currency',
    TaxCurrencyCode: 'Tax accounting currency', CalculationRate: 'exchange rate', SourceCurrencyCode: 'from currency',
    TargetCurrencyCode: 'to currency', TaxAmount: 'tax amount', TaxableAmount: 'taxable amount', LineExtensionAmount: 'net amount',
    TaxExclusiveAmount: 'total without tax', TaxInclusiveAmount: 'total with tax', PayableAmount: 'amount due',
    PrepaidAmount: 'amount already paid', AllowanceTotalAmount: 'total allowances', ChargeTotalAmount: 'total charges',
    InvoicedQuantity: 'quantity', CreditedQuantity: 'quantity', PriceAmount: 'unit price', BaseQuantity: 'price base quantity',
    StreetName: 'street', AdditionalStreetName: 'street, second line', CityName: 'city', CountrySubentity: 'emirate or region',
    PostalZone: 'postcode', PaymentMeansCode: 'payment method code', BuyerReference: 'Buyer reference',
    schemeID: 'scheme', currencyID: 'currency', unitCode: 'unit', schemeAgencyID: 'registration type',
    schemeAgencyName: 'registering authority', listID: 'code list', ItemClassificationCode: 'classification code',
    TaxExemptionReasonCode: 'exemption reason code', TaxExemptionReason: 'exemption reason', ElectronicMail: 'email',
  };
  function segments(path) {
    return String(path || '').replace(/\[namespace-uri\(\)='[^']*'\]/g, '').replace(/Q\{[^}]*\}/g, '').split('/').filter(Boolean).map((s) => {
      const m = /^(@)?(?:\*:|[A-Za-z]+:)?([A-Za-z]+)(?:\[(\d+)\])?$/.exec(s);
      return m ? { name: m[2], idx: m[3] ? Number(m[3]) : 0 } : { name: s, idx: 0 };
    });
  }
  const spaced = (name) => name.replace(/ID$/, ' ID').replace(/([a-z])([A-Z])/g, '$1 $2').toLowerCase();
  function place(path) {
    const segs = segments(path), out = [];
    segs.forEach((s, i) => {
      const pair = i ? segs[i - 1].name + '/' + s.name : '';
      let w;
      if (PAIR[pair] !== undefined) w = PAIR[pair];
      else if (PART[s.name] !== undefined) w = PART[s.name] && REPEATS.has(s.name) && s.idx && !/Total$/.test(s.name) ? PART[s.name] + ' ' + s.idx : PART[s.name];
      else w = WORD[s.name] || spaced(s.name);
      if (w) out.push(w);
    });
    if (!out.length) return 'The invoice as a whole';
    const t = out.join(' · ');
    return t.charAt(0).toUpperCase() + t.slice(1);
  }
  const tidyPath = (path) => String(path || '').replace(/\[namespace-uri\(\)='[^']*'\]/g, '').replace(/\*:/g, '');

  /* ---------- stages ---------- */

  const STAGE = {
    waiting: ['Being worked on', ''], needs_answer: ['Needs your answer', 'ask'], ready: ['Ready to approve', 'ask'],
    stuck: ['Stuck', 'bad'], approved: ['Approved, queued to send', ''], sent: ['Sent', ''],
    accepted: ['Accepted by the buyer', 'good'], rejected_by_buyer: ['Rejected by the buyer', 'bad'],
    send_failed: ['Could not be sent', 'bad'], sent_before: ['Already sent', ''],
  };
  const stageTag = (s) => h('span', { class: 'stage ' + ((STAGE[s] || [])[1] || '') }, (STAGE[s] || [s])[0]);
  const GROUPS = [
    ['Needs your answer', ['needs_answer'], 'Your records do not prove a value, so nothing was written.'],
    ['Ready for your approval', ['ready'], 'Every change is proved and the official check passes.'],
    ['Stuck', ['stuck', 'send_failed', 'rejected_by_buyer'], 'Needs a person to look.'],
    ['Being worked on', ['waiting'], ''],
    ['On its way', ['approved', 'sent'], 'Approved by a person, waiting for the buyer.'],
    ['Done', ['accepted'], 'Sent once and accepted.'],
  ];

  /* ---------- frame ---------- */

  function frame(page, body, extra) {
    const me = S.me, sys = me.system || {};
    const nav = [['desk', '#/', 'Desk'], ['causes', '#/causes', 'Causes'], ['ahead', '#/ahead', 'Rule changes ahead'], ['record', '#/record', 'Record']];
    const kids = [
      h('header', { class: 'mast' },
        h('a', { class: 'brand', href: '#/' }, h('img', { src: '/mark.svg', alt: '' }), h('span', {}, 'SecondPass')),
        h('nav', { 'aria-label': 'Main' }, nav.map(([id, href, text]) =>
          h('a', { href, 'aria-current': id === page ? 'page' : null }, text))),
        h('div', { class: 'who' },
          h('span', { class: 'pack', title: 'The official rules this company is checked against' }, packName(me.rule_pack, me.rule_version)),
          h('span', {}, h('strong', {}, me.name), ' · ', me.label || mono(me.tenant)),
          h('button', { class: 'link', onclick: signOut }, 'Sign out'))),
    ];
    if (!sys.uses_model) {
      kids.push(h('div', { class: 'notice' }, h('b', {}, 'Working without a model. '),
        'Only corrections proved by your records, the official rules or arithmetic are made. Everything else becomes a question for you.'));
    } else if (!sys.model_reachable) {
      kids.push(h('div', { class: 'notice' }, h('b', {}, 'The model cannot be reached. '),
        'Only corrections proved by your records, the official rules or arithmetic are made until it is back. Everything else becomes a question for you.'));
    }
    for (const x of [].concat(extra || [])) if (x) kids.push(x);
    kids.push(h('main', {}, body));
    kids.push(h('footer', { class: 'foot' },
      h('span', {}, 'Sending to: ' + (sys.sending_to || 'nowhere')),
      sys.uses_model ? h('span', {}, 'Model: ' + sys.model + ' · spent $' + Number(sys.spent_usd || 0).toFixed(4) + ' of $' + Number(sys.spend_cap_usd || 0).toFixed(2)) : null,
      h('span', {}, 'Companies and documents here are synthetic. The rules are the official ones.'),
      h('button', { class: 'link', onclick: () => {
        S.wording = !S.wording; localStorage.setItem('sp.wording', S.wording ? 'on' : 'off'); repaint();
      } }, 'Rule wording: ' + (S.wording ? 'shown' : 'hidden'))));
    return kids;
  }

  async function signOut() {
    try { await api('/api/logout', {}); } catch (e) { /* already out */ }
    S.me = null; location.hash = '#/'; show();
  }

  /* ---------- sign in ---------- */

  async function door() {
    let companies = [];
    let problem = null;
    try { companies = (await api('/api/companies')).companies; } catch (e) { problem = e.message; }
    const select = h('select', { id: 'company', required: true },
      companies.map((c) => h('option', { value: c.id }, (c.label || c.id) + '   ' + packName(c.rule_pack, c.rule_version))));
    const name = h('input', { type: 'text', id: 'name', required: true, autocomplete: 'name', placeholder: 'Your name, as it will appear on approvals' });
    const err = h('p', { class: 'err', role: 'alert' }, problem || '');
    const form = h('form', { onsubmit: async (ev) => {
      ev.preventDefault(); err.textContent = '';
      try { await api('/api/login', { tenant: select.value, name: name.value }); S.me = null; location.hash = '#/'; show(); }
      catch (e) { err.textContent = e.message; }
    } },
      h('div', {}, h('label', { for: 'company' }, 'Company'), select),
      h('div', {}, h('label', { for: 'name' }, 'Your name'), name),
      h('div', {}, h('button', { class: 'btn primary', type: 'submit', disabled: !companies.length }, 'Open the desk')), err);
    root.replaceChildren(h('div', { class: 'door' }, h('div', { class: 'card' },
      h('div', { class: 'brand' }, h('img', { src: '/mark.svg', alt: '' }), h('span', {}, 'SecondPass')),
      h('h1', {}, 'Rejected e-invoices, corrected only with proof.'),
      h('p', { class: 'quiet' }, 'Every change shows where its value came from. Where your records do not prove a value, you are asked.'),
      companies.length || problem ? null : h('p', { class: 'err' }, 'No company is set up yet. Start the service with a folder of companies.'),
      form,
      h('p', { class: 'fine' }, 'Demonstration sign-in: there is no password. Each company\u2019s invoices and records are kept in a separate store, and a session can open only its own company.'))));
    name.focus();
  }

  /* ---------- desk ---------- */

  function rowSentence(c) {
    const ch = c.changes, q = c.open_questions;
    if (c.working || c.stage === 'waiting') return 'Being worked on';
    if (c.stage === 'needs_answer') {
      return (ch ? plural(ch, 'change') + ' proved. ' : 'Nothing could be proved from your records. ') + plural(q, 'question') + ' for you.';
    }
    if (c.stage === 'ready') return plural(ch, 'change') + ', each one proved. Passes the official check.';
    if (c.stage === 'stuck') return 'Still rejected after ' + plural(ch, 'change') + '.';
    if (c.stage === 'approved') return 'Approved. Waiting to be sent.';
    if (c.stage === 'sent') return 'Sent. Waiting for the buyer.';
    if (c.stage === 'accepted') return 'Sent once, accepted by the buyer.';
    if (c.stage === 'rejected_by_buyer') return 'The buyer rejected the corrected invoice.';
    if (c.stage === 'send_failed') return 'Could not be delivered.';
    return '';
  }

  function bringIn() {
    const area = h('textarea', { id: 'xml', spellcheck: 'false', placeholder: '<Invoice xmlns="urn:oasis:names:specification:ubl:schema:xsd:Invoice-2" …>' });
    const err = h('p', { class: 'err', role: 'alert' });
    const file = h('input', { type: 'file', accept: '.xml,text/xml,application/xml', onchange: async () => {
      if (file.files[0]) area.value = await file.files[0].text();
    } });
    return h('section', { class: 'drawer' },
      h('h3', {}, 'Bring in a rejected invoice'),
      h('p', { class: 'quiet small' }, 'Choose the invoice file your buyer or the network rejected, or paste it. It is checked against ' + packName(S.me.rule_pack, S.me.rule_version) + ' and, if it fails, a case is opened.'),
      h('div', { class: 'acts' }, file),
      h('div', { class: 'acts' }, area),
      h('div', { class: 'acts' },
        h('button', { class: 'btn primary', onclick: async () => {
          err.textContent = '';
          if (!area.value.trim()) { err.textContent = 'Choose a file or paste the invoice first.'; return; }
          try { const r = await api(base() + '/cases', { xml: area.value }); S.bringIn = false; location.hash = '#/case/' + r.case_id; }
          catch (e) { err.textContent = e.message; }
        } }, 'Check and open a case'),
        h('button', { class: 'btn', onclick: () => { S.bringIn = false; repaint(); } }, 'Cancel')),
      err);
  }

  const desk = {
    id: 'desk',
    load: () => api(base() + '/cases'),
    poll: (d) => d.cases.some((c) => c.working || ['waiting', 'approved', 'sent'].includes(c.stage)),
    draw(d) {
      const st = d.stages || {}, n = (k) => st[k] || 0;
      const lede = h('h1', { class: 'lede' });
      const ask = n('needs_answer'), ready = n('ready'), stuck = n('stuck') + n('send_failed') + n('rejected_by_buyer');
      if (!d.cases.length) lede.append('No rejected invoices yet.');
      else if (!ask && !ready && !stuck) lede.append('Nothing needs you right now.');
      else {
        const parts = [];
        if (ask) parts.push([h('em', {}, String(ask)), ask === 1 ? ' invoice needs an answer from you.' : ' invoices need an answer from you.']);
        if (ready) parts.push([h('em', {}, String(ready)), ready === 1 ? ' is ready to approve.' : ' are ready to approve.']);
        if (stuck) parts.push([h('em', {}, String(stuck)), stuck === 1 ? ' is stuck.' : ' are stuck.']);
        parts.forEach((p, i) => { if (i) lede.append(' '); lede.append(...p); });
      }
      const out = [h('div', { class: 'head' },
        h('div', {}, lede, h('p', { class: 'sub' },
          plural(d.cases.length, 'invoice') + ' rejected under ' + packName(S.me.rule_pack, S.me.rule_version) + '. Nothing is sent until a person approves it.')),
        S.bringIn ? null : h('button', { class: 'btn', onclick: () => { S.bringIn = true; repaint(); } }, 'Bring in a rejected invoice'))];
      if (S.bringIn) out.push(bringIn());
      for (const [title, stages, why] of GROUPS) {
        const rows = d.cases.filter((c) => stages.includes(c.stage));
        if (!rows.length) continue;
        const all = S.open[title], shown = all ? rows : rows.slice(0, 8);
        out.push(h('section', {},
          h('h2', { class: 'band' }, title, h('span', { class: 'n' }, String(rows.length)), h('span', { class: 'why' }, why)),
          h('ul', { class: 'rows' }, shown.map((c) => h('li', {}, h('a', { href: '#/case/' + c.case_id },
            h('span', { class: 'inv' }, c.invoice_id || c.case_id),
            h('span', { class: 'rules' }, rules(c.failed_rules, '  ')),
            h('span', { class: 'what' }, c.working ? h('span', { class: 'busy' }) : null, rowSentence(c)),
            h('span', { class: 'when' }, when(c.opened_at)))))),
          rows.length > 8 ? h('p', { class: 'more' }, h('button', { class: 'link', onclick: () => { S.open[title] = !all; repaint(); } },
            all ? 'Show fewer' : 'Show all ' + rows.length)) : null));
      }
      return frame('desk', out);
    },
  };

  /* ---------- case ---------- */

  function proofLine(c) {
    const p = c.proof || {}, s = String(c.strength || '');
    if (p.kind === 'record') {
      if (s === 'mapping_constant') return ['Your connector writes the same fixed value here on every invoice.'];
      const line = ['Your record ', mono(p.source), ' holds this value in ', mono(p.field), '.'];
      if (s.startsWith('record_offmap')) line.push(' The field your connector points at did not pass; this is the only other reading of that record that does.');
      else if (p.via && p.via !== 'trim' && p.via !== 'none') line.push(' Read as ', mono(p.via), '.');
      return line;
    }
    if (p.kind === 'document') return ['Quoted from document ', mono(p.source), ': ', h('q', {}, p.quote || ''), p.via && p.via !== 'trim' ? [' Read as ', mono(p.via), '.'] : ''];
    if (p.kind === 'compute') {
      const sum = mono(p.expr || '');
      if (s === 'compute_kept') return ['The invoice already worked this number out this way. Worked out again from the corrected numbers: ', sum, '.'];
      if (s === 'compute_converted') return ['The tax total, converted at the rate stated on this invoice: ', sum, '.'];
      if (s === 'compute_example') return ['No official rule checks this number. The sum is the one the rule publisher\u2019s own example invoices follow: ', sum, '.'];
      return ['Worked out from the invoice\u2019s own numbers: ', sum, '.'];
    }
    if (p.kind === 'rule') {
      if (s === 'rule_echo') return ['Rule ', mono(p.rule), ' requires this field to repeat a value the invoice states elsewhere.'];
      if (s === 'rule_one_keystroke') return ['Rule ', mono(p.rule), ' rejected what was written. This is the only one-character correction it accepts.'];
      if (s === 'rule_nearest') return ['Rule ', mono(p.rule), ' accepts a short list of values. This is the one closest to what was written.'];
      return ['Rule ', mono(p.rule), ' accepts only this value.'];
    }
    if (p.kind === 'example') return ['No official rule fixes this value. Every example invoice from the rule publisher writes the same one here.'];
    if (p.kind === 'breakdown') return ['Every line in this tax category states this value. The tax breakdown repeats it.'];
    if (p.kind === 'human') return ['Given by a person in answer to a question on this case.'];
    return ['No proof was given for this value.'];
  }
  /* Proofs that rest on a reading of the evidence, not on the evidence alone. The screen says so. */
  const READINGS = ['record_offmap', 'rule_one_keystroke', 'rule_nearest', 'pack_example', 'compute_example'];
  function stamp(c) {
    if (!c.accepted) return h('div', { class: 'stamp no' }, 'Refused', h('small', {}, 'not written'));
    const kind = (c.proof || {}).kind, s = String(c.strength || '');
    const by = { record: 'your record', document: 'document', compute: 'arithmetic', rule: 'official rule', human: 'a person', example: 'published examples', breakdown: 'the invoice\u2019s lines' }[kind] || kind;
    const reading = READINGS.some((r) => s.startsWith(r));
    return h('div', { class: 'stamp' + (reading ? ' reading' : '') }, kind === 'human' ? 'Answered' : reading ? 'Best reading' : 'Proved', h('small', {}, by));
  }
  function entry(c) {
    const before = c.before === null || c.before === undefined || c.before === ''
      ? h('span', { class: 'old none' }, 'missing') : h('span', { class: 'old' }, c.before);
    const after = c.op === 'remove' ? h('span', { class: 'old none' }, 'removed') : h('span', { class: 'new' }, c.value);
    return h('li', { class: 'entry' + (c.accepted ? '' : ' refused') },
      h('div', {},
        h('div', { class: 'field' }, place(c.path)),
        h('div', { class: 'path' }, c.path),
        h('div', { class: 'values' }, before, h('span', { class: 'arrow', 'aria-label': 'becomes' }, '\u2192'), after),
        h('p', { class: 'proof' }, c.accepted ? proofLine(c) : (c.reason || 'The checker could not confirm where this value comes from.'))),
      stamp(c));
  }

  function question(v, q, live) {
    const key = v.case_id + '|' + q.path;
    const m = /^The official rule (\S+) rejects this invoice: (.*?) (?:\/|The company's data does not prove)/.exec(q.text || '');
    const what = place(q.path);
    const kids = [h('div', { class: 'field' }, what), h('div', { class: 'path' }, q.path)];
    if (m) {
      kids.push(h('p', { class: 'q' }, 'Rule ', mono(m[1]), ' rejects this invoice and your records do not prove a value. What is the correct ' + what.replace(/^.*· /, '').toLowerCase() + '?'));
      if (S.wording) kids.push(h('p', { class: 'knows' }, m[2]));
    } else kids.push(h('p', { class: 'q' }, q.text));
    if (!q.open) {
      kids.push(h('p', { class: 'ans' }, q.answer));
      kids.push(h('p', { class: 'quiet small' }, 'Answered by ' + (q.answered_by || 'a person') + ', ' + when(q.answered_at)));
      return h('li', { class: 'query done' }, kids);
    }
    if (live) {
      const input = h('input', { type: 'text', 'aria-label': 'Answer for ' + what, 'data-key': key, value: S.drafts[key] || '',
        oninput: () => { S.drafts[key] = input.value; }, autocomplete: 'off', spellcheck: 'false' });
      const err = h('p', { class: 'err', role: 'alert' });
      kids.push(h('form', { onsubmit: async (ev) => {
        ev.preventDefault(); err.textContent = '';
        if (!input.value.trim()) { err.textContent = 'Type the value first.'; return; }
        try { await api(base() + '/cases/' + v.case_id + '/answer', { path: q.path, value: input.value.trim() }); delete S.drafts[key]; show(); }
        catch (e) { err.textContent = e.message; }
      } }, input, h('button', { class: 'btn', type: 'submit' }, 'Record this answer')));
      kids.push(h('p', { class: 'quiet small' }, 'Your answer is written into the record under your name and the invoice is checked again.'));
      kids.push(err);
    }
    return h('li', { class: 'query' }, kids);
  }

  const EVENT = {
    case_opened: 'Invoice arrived', findings: 'Official check: rejected', proposed: 'Corrections written down',
    verdict: 'Official check on the correction', question: 'Question asked', answer: 'Answer recorded',
    approved: 'Approved by a person', sent: 'Sent', receipt: 'Receipt from the access point',
    buyer_accepted: 'Buyer accepted', buyer_rejected: 'Buyer rejected', send_failed: 'Sending failed',
  };
  function tape(v) {
    const items = [];
    for (const e of v.events) {
      const last = items[items.length - 1];
      if (e.kind === 'step' && last && last.kind === 'step' && last.shown === e.shown) { last.n++; last.seq = e.seq; last.at = e.at; last.hash = e.hash; }
      else items.push({ ...e, n: 1 });
    }
    return h('aside', { class: 'tape', 'aria-label': 'Record of this case' },
      h('h2', {}, 'Record'),
      h('p', { class: 'how' }, 'Each entry is sealed to the one before it. Choose one to see the case as it stood then.'),
      h('ol', {}, items.map((e) => h('li', {
        class: [e.shown ? '' : 'later', ['approved', 'answer'].includes(e.kind) ? 'mark' : '', v.historic && e.seq === v.as_of_seq ? 'at' : ''].join(' ').trim() || null,
      }, h('button', { onclick: () => { location.hash = '#/case/' + v.case_id + '?at=' + e.seq; } },
        h('span', { class: 'ek' }, e.kind === 'step' ? plural(e.n, 'work step') : (EVENT[e.kind] || e.kind.replace(/_/g, ' '))),
        h('span', { class: 'em' }, '#' + e.seq + '  ' + clock(e.at) + '  ' + String(e.hash).slice(0, 10)))))),
      h('p', { class: 'more' }, h('a', { class: 'link', href: '#/record' }, 'Check the whole record')));
  }

  function stepDetail(s) {
    const bits = [];
    if (s.records) bits.push('Records: ' + s.records);
    if (s.documents) bits.push('Documents: ' + s.documents);
    if (s.validations) bits.push(plural(s.validations, 'run') + ' of the official check');
    if (s.accepted !== undefined || s.refused !== undefined) bits.push((s.accepted || 0) + ' accepted, ' + (s.refused || 0) + ' refused');
    if (s.failures_left) bits.push(plural(s.failures_left, 'failure') + ' left');
    if (s.tokens_in) bits.push(s.tokens_in + ' tokens read, ' + (s.tokens_out || 0) + ' written');
    return bits.join(' · ');
  }

  /* What the model was given at this step and what it answered. The text it was given quotes the official rules. */
  function stepShown(s) {
    if (!s.saw) return null;
    const out = [h('details', { class: 'shown' }, h('summary', {}, 'What the model was shown (' + s.saw.length.toLocaleString('en') + ' characters)'),
      S.wording ? h('pre', {}, s.saw) : h('p', {}, 'This text quotes the official rules. Turn rule wording on at the foot of the page to read it.'))];
    if (s.answered) out.push(h('details', { class: 'shown' }, h('summary', {}, 'What it answered'), h('pre', {}, JSON.stringify(s.answered, null, 2))));
    return out;
  }

  function recheckBox(v) {
    const r = S.recheck[v.case_id];
    const box = h('div', { class: 'recheck' });
    box.append(h('button', { class: 'btn', onclick: async () => {
      S.recheck[v.case_id] = { busy: true }; repaint();
      try { S.recheck[v.case_id] = await api(base() + '/cases/' + v.case_id + '/recheck'); }
      catch (e) { S.recheck[v.case_id] = { error: e.message }; }
      repaint();
    }, disabled: r && r.busy }, r && r.busy ? 'Checking\u2026' : 'Run the official check again on every stored version'));
    if (!r || r.busy) return box;
    if (r.error) { box.append(h('p', { class: 'err' }, r.error)); return box; }
    box.append(h('p', { class: r.reproduced ? 'ok' : 'bad' }, r.reproduced
      ? 'Reproduced. The stored files give the same verdicts today as they did then, under the same rule files.'
      : (r.rule_files_unchanged ? 'Not reproduced. A stored file gives a different verdict today.' : 'The rule files on this machine are not the ones used then, so the verdicts cannot be compared like for like.')));
    box.append(h('table', {},
      h('thead', {}, h('tr', {}, h('th', {}, 'File'), h('th', {}, 'Fingerprint'), h('th', {}, 'Then'), h('th', {}, 'Today'), h('th', {}, ''))),
      h('tbody', {}, r.documents.map((d) => h('tr', {},
        h('td', {}, d.what), h('td', {}, mono(String(d.sha256).slice(0, 12))),
        h('td', {}, d.then.passes ? 'passes' : 'rejected: ' + rules(d.then.fatal_rule_ids, ', ')),
        h('td', {}, d.now.passes ? 'passes' : 'rejected: ' + rules(d.now.fatal_rule_ids, ', ')),
        h('td', { class: d.same_verdict ? 'ok' : 'bad' }, d.same_verdict ? 'same' : 'different'))))));
    box.append(h('p', { class: 'quiet small' }, 'Rule files then ', mono(String(r.rule_fingerprint_then).slice(0, 12)), ', today ', mono(String(r.rule_fingerprint_now).slice(0, 12)), '.'));
    return box;
  }

  function casePage(id, at) {
    return {
      id: 'desk',
      load: () => api(base() + '/cases/' + encodeURIComponent(id) + (at ? '?at=' + encodeURIComponent(at) : '')),
      poll: (v) => !v.historic && (v.working || ['waiting', 'approved', 'sent'].includes(v.stage)),
      draw(v) {
        const live = !v.historic;
        const ver = v.versions[v.versions.length - 1];
        const fatal = v.arrived.findings.filter((f) => f.flag === 'fatal');
        const warnings = v.arrived.findings.length - fatal.length;
        const main = [
          h('a', { class: 'crumb', href: '#/' }, '\u2190 Desk'),
          h('div', { class: 'title' }, h('h1', {}, 'Invoice ', mono(v.invoice_id || v.case_id)), stageTag(v.stage),
            v.working ? h('span', { class: 'quiet small' }, h('span', { class: 'busy' }), 'working') : null),
          h('p', { class: 'sub' }, 'Arrived ' + when(v.opened_at) + ' · checked against ' + packName(v.rule_pack, v.rule_version)
            + (v.as_of ? ' as in force on ' + v.as_of : '') + ' · ' + money(v.spent_usd)),
        ];
        if (v.work_error) main.push(h('p', { class: 'err' }, 'The last attempt to work on this case failed: ' + v.work_error));

        // why it was rejected
        const shownF = fatal.slice(0, 8);
        main.push(h('section', {},
          h('h2', { class: 'band' }, 'Why it was rejected', h('span', { class: 'n' }, String(fatal.length)),
            h('span', { class: 'why' }, warnings ? plural(warnings, 'warning') + ' as well, not blocking' : '')),
          h('ul', { class: 'findings' }, shownF.map((f) => h('li', {},
            h('span', { class: 'rule' }, rule(f.rule)),
            h('div', {}, h('div', { class: 'where' }, place(f.location)),
              S.wording ? h('div', { class: 'word' }, String(f.text || '').replace(/^\[[^\]]+\]-?\s*/, '')) : null))),
            fatal.length > shownF.length ? h('li', {}, h('span', {}), h('div', { class: 'quiet small' }, 'and ' + (fatal.length - shownF.length) + ' more of the same kind')) : null)));

        // what changed
        if (ver) {
          const acc = ver.changes.filter((c) => c.accepted), ref = ver.changes.filter((c) => !c.accepted);
          main.push(h('section', {},
            h('h2', { class: 'band' }, 'What was changed', h('span', { class: 'n' }, String(acc.length)),
              h('span', { class: 'why' }, ref.length ? plural(ref.length, 'proposed change') + ' refused for lack of proof' : 'Nothing is written without a proof the checker confirmed')),
            h('div', { class: 'slip' },
              h('div', { class: 'slip-head' },
                h('span', {}, 'Correction slip · version ' + ver.version_no + (v.versions.length > 1 ? ' of ' + v.versions.length : '')),
                h('span', { class: 'mono' }, String(ver.payload_sha256 || '').slice(0, 16))),
              ver.changes.length ? h('ul', {}, ver.changes.map(entry))
                : h('p', { class: 'slip-none' }, 'Nothing was changed. Your records do not prove a value for what the rules ask for, so nothing was written.'))));
        } else if (!v.working && v.stage !== 'waiting') {
          main.push(h('section', {}, h('h2', { class: 'band' }, 'What was changed'), h('p', { class: 'empty' }, 'No correction has been written yet.')));
        }

        // questions
        if (v.questions.length) {
          const openQ = v.questions.filter((q) => q.open).length;
          main.push(h('section', {},
            h('h2', { class: 'band' }, 'Questions for you', h('span', { class: 'n' }, String(openQ)),
              h('span', { class: 'why' }, 'Asked because guessing would make the invoice pass and be untrue')),
            h('ul', {}, v.questions.map((q) => question(v, q, live)))));
        }

        // result and approval
        if (ver && ver.verdict) {
          const pass = ver.verdict.passes;
          const res = h('div', { class: 'result ' + (pass ? 'pass' : 'fail') },
            h('div', {},
              h('p', { class: 'say' }, pass ? 'The corrected invoice passes the official check.' : 'The official check still rejects this version.'),
              pass ? null : h('p', { class: 'rule-list' }, rules(ver.verdict.fatal_rule_ids, '  '))));
          if (live && !v.approval) {
            const err = h('p', { class: 'err', role: 'alert' });
            res.append(h('div', {}, h('button', { class: 'btn primary', disabled: !v.can_approve, onclick: async (ev) => {
              ev.target.disabled = true;
              try { const r = await api(base() + '/cases/' + v.case_id + '/approve', { version_no: ver.version_no }); if (!r.ok) S.flash = r.reason; show(); }
              catch (e) { err.textContent = e.message; ev.target.disabled = false; }
            } }, 'Approve and send'), err));
          }
          const sec = [h('h2', { class: 'band' }, 'Result'), res];
          if (S.flash) { sec.push(h('p', { class: 'err' }, S.flash)); S.flash = null; }
          if (live && !v.approval && v.blockers.length) sec.push(h('ul', { class: 'blockers' }, v.blockers.map((b) => h('li', {}, b.replace('SP-XSD', 'invoice format')))));
          if (v.approval || v.delivery || v.buyer) {
            sec.push(h('ul', { class: 'trail' },
              v.approval ? h('li', {}, h('span', { class: 'k' }, 'Approved'), h('span', { class: 'v' }, 'by ' + v.approval.by + ', ' + when(v.approval.at) + ' · version ' + v.approval.version_no)) : null,
              v.delivery ? h('li', {}, h('span', { class: 'k' }, 'Sent'), h('span', { class: 'v' }, when(v.delivery.at) + ' · receipt ', mono(v.delivery.receipt || ''), ' · ' + plural(v.delivery.attempts || 1, 'attempt'))) : null,
              v.buyer ? h('li', {}, h('span', { class: 'k' }, 'Buyer'), h('span', { class: 'v' }, (v.buyer.accepted ? 'accepted' : 'rejected' + (v.buyer.reason ? ': ' + v.buyer.reason : '')) + ', ' + when(v.buyer.at))) : null));
          }
          main.push(h('section', {}, sec));
        }

        // how it got here
        const steps = v.versions.flatMap((x) => x.steps || []);
        // Each step records the clock when it finished, so its own time is the gap to the step before it.
        const took = steps.map((s, i) => Math.max(0, (s.at_ms || 0) - (i > 0 && s.step > 1 ? steps[i - 1].at_ms || 0 : 0)));
        if (steps.length) {
          main.push(h('section', {},
            h('h2', { class: 'band' }, 'How it got here', h('span', { class: 'n' }, String(steps.length)),
              h('span', { class: 'why' }, 'Every step, what it cost and how long it took')),
            h('table', { class: 'steps' },
              h('thead', {}, h('tr', {}, h('th', {}, ''), h('th', {}, 'Step'), h('th', { class: 'n' }, 'Time'), h('th', { class: 'n' }, 'Cost'))),
              h('tbody', {}, steps.map((s, i) => h('tr', {},
                h('td', { class: 'i' }, (v.versions.length > 1 ? s.version_no + '.' : '') + s.step),
                h('td', {}, s.did, stepDetail(s) ? h('div', { class: 'detail' }, stepDetail(s)) : null, stepShown(s)),
                h('td', { class: 'n' }, took[i] + ' ms'),
                h('td', { class: 'n' }, s.spent_usd ? '$' + Number(s.spent_usd).toFixed(4) : '\u2013')))))));
        }

        if (v.versions.length > 1) {
          main.push(h('section', {},
            h('h2', { class: 'band' }, 'Earlier versions', h('span', { class: 'n' }, String(v.versions.length - 1))),
            h('ul', { class: 'trail' }, v.versions.slice(0, -1).map((x) => h('li', {},
              h('span', { class: 'k' }, 'Version ' + x.version_no),
              h('span', { class: 'v' }, plural(x.changes.filter((c) => c.accepted).length, 'change') + ' · '
                + (x.verdict && x.verdict.passes ? 'passed' : 'rejected' + (x.verdict ? ': ' + rules(x.verdict.fatal_rule_ids, ', ') : '')) + ' · ',
                h('a', { class: 'link', href: '#/case/' + v.case_id + '?at=' + x.verdict.seq }, 'see the case then')))))));
        }

        if (live) main.push(h('section', {}, h('h2', { class: 'band' }, 'Check it again',
          h('span', { class: 'why' }, 'For when someone asks about this invoice months from now')), recheckBox(v)));

        main.push(h('details', { class: 'file' }, h('summary', {}, 'Invoice file as it arrived'), h('pre', {}, v.original_xml || '')));
        if (v.current_xml && v.current_xml !== v.original_xml) {
          main.push(h('details', { class: 'file' }, h('summary', {}, 'Invoice file after correction'), h('pre', {}, v.current_xml)));
        }

        const past = v.historic ? h('div', { class: 'notice past' },
          h('span', {}, h('b', {}, 'You are looking at the past. '), 'This is the case as it stood at entry #' + v.as_of_seq + ', ' + when(v.as_of_time) + '. Nothing can be changed here.'),
          h('a', { class: 'link', href: '#/case/' + v.case_id }, 'Return to now')) : null;
        const altered = v.log_intact === false ? h('div', { class: 'notice altered', role: 'alert' },
          h('b', {}, 'This company\u2019s record has been altered since it was written. '), 'Do not rely on what this page shows.',
          v.log_broken_reason ? h('span', { class: 'detail' }, 'First broken entry: ' + v.log_broken_reason) : null) : null;
        return frame('desk', h('div', { class: 'case' }, h('div', {}, main), tape(v)), [altered, past]);
      },
    };
  }

  /* ---------- one cause, many invoices ---------- */

  // How an entry of the field map reads today or would read: the company field it takes and how it is changed.
  const mapping = (e) => e ? e.from + (e.via && e.via !== 'identity' ? '  via ' + e.via : '') : null;
  const sameCause = (a, b) => a.kind === b.kind && a.ref === b.ref;

  function causeBlock(g, questions) {
    const kids = [], m = g.mapping, r = g.record, rp = g.replay;
    if (m) {
      kids.push(h('div', { class: 'field' }, 'Your field map fills ' + place(m.path) + ' wrongly'),
        h('div', { class: 'path' }, tidyPath(m.path)));
    } else {
      kids.push(h('div', { class: 'field' }, 'Your record ', mono(r.record), ' holds a ' + r.field + ' that the official rules reject'),
        h('div', { class: 'path' }, r.record + ' \u00b7 ' + r.field));
    }
    if (g.findings.length) kids.push(h('p', { class: 'proof' }, rejectedBy(g)));
    const today = m ? mapping(m.today) : r.today, proposed = m ? mapping(m.proposed) : r.proposed;
    kids.push(h('div', { class: 'values' },
      today === null || today === undefined ? h('span', { class: 'old none' }, m ? 'no entry' : 'not found in your records') : h('span', { class: proposed ? 'old' : 'new' }, today),
      proposed ? [h('span', { class: 'arrow', 'aria-label': 'would become' }, '\u2192'), h('span', { class: 'new' }, proposed)] : null));
    if (!proposed) kids.push(h('p', { class: 'proof' }, 'No change is proposed.'));
    if (rp) {
      const sent = plural(rp.history_replayed, 'invoice') + ' you have already sent';
      kids.push(h('p', { class: 'proof' }, 'Replayed: ', plural(rp.fixed, 'rejected invoice') + ' fixed, ' + rp.now_pass + ' of them now pass the official check, '
        + plural(rp.new_findings, 'new finding') + '. '
        + (rp.also_pass ? plural(rp.also_pass, 'more invoice') + ' that this entry left too broken to check rule by rule ' + (rp.also_pass === 1 ? 'passes' : 'pass') + ' with the change too. ' : '')
        + (rp.history_replayed === 0 ? 'No invoice you have already sent uses this entry.'
          : rp.history_changed === 0 && rp.history_reproduced === 0
            ? 'None of the ' + sent + ' would change. None of them carries this value, so none confirms the new source either.'
            : 'Of the ' + sent + ' that use this entry, ' + rp.history_changed + ' would change and ' + rp.history_reproduced + ' come out exactly as sent.')));
    }
    // With a replay shown, the engine's own decision repeats the same numbers, so it is left out.
    if (!rp) for (const d of g.decisions) kids.push(h('p', { class: 'proof' }, g.decisions.length > 1 ? plural(d.invoices, 'invoice') + ': ' : '', d.decision));
    const notes = g.decisions.flatMap((d) => d.notes || []);
    if (notes.length) kids.push(h('details', { class: 'small quiet' }, h('summary', {}, 'How this was worked out'), h('ul', {}, notes.map((x) => h('li', {}, x)))));
    for (const q of questions.filter((x) => sameCause(x, g))) {
      kids.push(h('div', { class: 'query' }, h('p', { class: 'q' }, q.question),
        q.options.length ? h('ul', { class: 'small quiet' }, q.options.map((o) => h('li', {}, o.note || mapping(o) || ''))) : null));
    }
    return h('section', { class: 'slip cause' },
      h('div', { class: 'slip-head' }, h('span', {}, m ? 'Field map' : 'Record'), h('span', {}, plural(g.size, 'invoice'))),
      h('div', { class: 'entry' }, h('div', {}, kids)),
      invoiceRows(g.invoices));
  }
  function rejectedBy(g) {
    if (!g.findings.length) return '';
    return ['Fails ', g.findings.map((f, i) => [i ? ', ' : '', mono(rule(f.rule)),
      f.location && f.location !== '?' ? ' at ' + place(f.location) : '']), '.'];
  }
  function invoiceRows(list) {
    return h('ul', { class: 'rows' }, list.map((i) => h('li', {}, h('a', { href: '#/case/' + encodeURIComponent(i.case_id) },
      h('span', { class: 'inv' }, i.invoice_id || i.case_id),
      h('span', { class: 'rules' }, i.case_id),
      h('span', { class: 'what' }, stageTag(i.stage)),
      h('span', { class: 'when' }, '')))));
  }

  const causes = {
    id: 'causes',
    load: () => api(base() + '/causes'),
    poll: () => false,
    draw(v) {
      const known = v.groups.filter((g) => g.kind !== 'unknown'), unknown = v.groups.filter((g) => g.kind === 'unknown');
      const shared = known.filter((g) => g.size > 1), single = known.filter((g) => g.size === 1);
      const sharedInv = shared.reduce((n, g) => n + g.size, 0);
      if (v.rejected < 2 || !shared.length) {
        return frame('causes', [h('h1', { class: 'lede' }, v.rejected < 2
          ? 'Fewer than two invoices are waiting, so there is nothing to compare yet.'
          : 'None of the ' + v.rejected + ' rejected invoices share a mistake at the source.')]);
      }
      const out = [
        h('h1', { class: 'lede' }, h('em', {}, String(v.rejected)), ' rejected invoices. ', h('em', {}, String(sharedInv)), ' of them come from ',
          h('em', {}, String(shared.length)), shared.length === 1 ? ' mistake at the source.' : ' mistakes at the source.'),
        h('p', { class: 'sub' }, 'Each rejected invoice that has not been sent was traced back through your field map and your records, and each proposed change was replayed on the rejected invoices and on the '
          + plural(v.archived, 'invoice') + ' you have already sent. Nothing here is changed by SecondPass: your own team changes the mapping or the record, and this page shows the evidence.'),
      ];
      out.push(h('h2', { class: 'band' }, 'Shared by several invoices', h('span', { class: 'n' }, String(shared.length)), h('span', { class: 'why' }, 'Biggest first.')));
      shared.forEach((g) => out.push(causeBlock(g, v.questions)));
      if (single.length) {
        out.push(h('h2', { class: 'band' }, 'Behind one invoice each', h('span', { class: 'n' }, String(single.length)), h('span', { class: 'why' }, 'Still a mistake at the source, in one record.')));
        single.forEach((g) => out.push(causeBlock(g, v.questions)));
      }
      const loose = unknown.reduce((n, g) => n + g.size, 0);
      if (loose) {
        out.push(h('h2', { class: 'band' }, 'Needs work one invoice at a time', h('span', { class: 'n' }, String(loose)), h('span', { class: 'why' }, 'No shared cause was found.')));
        unknown.forEach((g) => out.push(h('section', { class: 'loose' },
          h('p', { class: 'proof' }, rejectedBy(g), ' ', g.decisions.length ? g.decisions.map((d) => d.decision).join(' ') : g.ref),
          invoiceRows(g.invoices))));
      }
      return frame('causes', out);
    },
  };

  /* ---------- rule changes ahead ---------- */

  const ahead = {
    id: 'ahead',
    async load() {
      const f = await api(base() + '/forecast');
      const to = S.forecastTo && f.other_versions.includes(S.forecastTo) ? S.forecastTo : f.other_versions[f.other_versions.length - 1];
      return { f, to, r: to ? await api(base() + '/forecast?to=' + encodeURIComponent(to)) : null };
    },
    poll: () => false,
    draw({ f, to, r }) {
      const out = [];
      if (!r) {
        out.push(h('h1', { class: 'lede' }, 'No other version of these rules is installed.'),
          h('p', { class: 'sub' }, 'When the next version of ' + packName(f.rule_pack) + ' is published, add it and this page will show which of your invoices it would reject.'));
        return frame('ahead', out);
      }
      const lede = h('h1', { class: 'lede' });
      if (!r.passing_today) lede.append('No invoice passes today, so there is nothing to test against ' + packName(r.rule_pack, r.to_version) + ' yet.');
      else if (!r.would_be_rejected) lede.append('All ', h('em', {}, String(r.passing_today)), ' invoices that pass today would still pass under ' + packName(r.rule_pack, r.to_version) + '.');
      else lede.append(h('em', {}, String(r.would_be_rejected)), ' of the ' + r.passing_today + ' invoices that pass today would be rejected under ' + packName(r.rule_pack, r.to_version) + '.');
      out.push(lede);
      out.push(h('p', { class: 'sub' }, 'Each invoice that passes ' + packName(r.rule_pack, f.in_force) + ' was run through the official ' + r.to_version + ' rule files, unchanged. '
        + (r.already_sent ? 'That includes ' + plural(r.already_sent, 'invoice') + ' already sent. ' : '')
        + (r.mandatory_from ? 'Version ' + r.to_version + ' becomes mandatory on ' + r.mandatory_from + '.' : '')));
      if (f.other_versions.length > 1) {
        const sel = h('select', { id: 'to', onchange: () => { S.forecastTo = sel.value; show(); } },
          f.other_versions.map((x) => h('option', { value: x, selected: x === to }, x)));
        out.push(h('div', { class: 'pick' }, h('label', { for: 'to' }, 'Compare with version'), sel));
      }
      if (r.by_rule.length) {
        const max = Math.max(...r.by_rule.map((b) => b.invoices));
        out.push(h('section', {},
          h('h2', { class: 'band' }, 'Rules that would reject them', h('span', { class: 'n' }, String(r.by_rule.length))),
          h('ul', { class: 'bars' }, r.by_rule.map((b) => {
            const fill = h('div', { class: 'fill' }); fill.style.width = Math.round(100 * b.invoices / max) + '%';
            return h('li', {}, h('span', { class: 'rule' }, b.rule), h('div', { class: 'track' }, fill), h('span', { class: 'n' }, plural(b.invoices, 'invoice')));
          }))));
      }
      const hit = r.invoices.filter((i) => i.rules.length);
      if (hit.length) {
        out.push(h('section', {},
          h('h2', { class: 'band' }, 'Invoices affected', h('span', { class: 'n' }, String(hit.length))),
          h('ul', { class: 'rows' }, hit.map((i) => h('li', {}, h(i.case_id ? 'a' : 'div', i.case_id ? { href: '#/case/' + i.case_id } : { class: 'row' },
            h('span', { class: 'inv' }, i.invoice_id || i.case_id),
            h('span', { class: 'rules' }, i.rules.join('  ')),
            h('span', { class: 'what' }, [...new Set(i.findings.map((x) => place(x.location)))].slice(0, 3).join('; ')),
            h('span', { class: 'when' }, (STAGE[i.stage] || [i.stage])[0])))))));
      }
      return frame('ahead', out);
    },
  };

  /* ---------- record ---------- */

  const record = {
    id: 'record',
    load: () => api(base() + '/audit'),
    poll: () => false,
    draw(a) {
      const out = [
        h('h1', { class: 'lede' }, a.ok
          ? ['The record is intact: ', h('em', {}, String(a.events_checked)), ' entries, each sealed to the one before it.']
          : ['The record was altered at entry ', h('em', {}, '#' + a.first_broken_seq), '.']),
        h('p', { class: 'sub' }, a.ok
          ? 'Every entry was read back just now and its seal recomputed. Changing or removing any past entry would break every seal after it.'
          : (a.reason || 'A stored entry no longer matches its seal.')),
        h('div', { class: 'seal' }, h('dl', {},
          h('dt', {}, 'Company'), h('dd', {}, mono(a.tenant)),
          h('dt', {}, 'Cases'), h('dd', {}, String(a.cases)),
          h('dt', {}, 'Entries checked'), h('dd', {}, String(a.events_checked)),
          h('dt', {}, 'Latest entry'), h('dd', {}, '#' + a.head_seq),
          h('dt', {}, 'Seal of the latest entry'), h('dd', {}, mono(a.head_hash)))),
        h('div', { class: 'acts pick' }, h('button', { class: 'btn', onclick: () => show() }, 'Check again')),
        h('div', { class: 'explain' },
          h('p', {}, 'What this proves: nothing inside this record was changed after it was written. What it does not prove: that the whole record was not replaced by a different one. For that, the seal of the latest entry has to be kept somewhere outside this machine, and this version does not do that yet.'),
          h('p', {}, 'To see one invoice as it stood on a past date, open its case and choose an entry in its record.')),
      ];
      return frame('record', out);
    },
  };

  /* ---------- routing and painting ---------- */

  function pick() {
    const [p, qs] = location.hash.replace(/^#\/?/, '').split('?');
    const parts = p.split('/').filter(Boolean);
    const q = new URLSearchParams(qs || '');
    if (parts[0] === 'case' && parts[1]) return casePage(decodeURIComponent(parts[1]), q.get('at'));
    if (parts[0] === 'causes') return causes;
    if (parts[0] === 'ahead') return ahead;
    if (parts[0] === 'record') return record;
    return desk;
  }

  function paint(page, data) {
    const active = document.activeElement, key = active && active.getAttribute && active.getAttribute('data-key');
    const pos = key ? [active.selectionStart, active.selectionEnd] : null;
    root.replaceChildren(...page.draw(data));
    if (key) {
      const again = [...root.querySelectorAll('[data-key]')].find((e) => e.getAttribute('data-key') === key);
      if (again) { again.focus(); try { again.setSelectionRange(pos[0], pos[1]); } catch (e) { /* not a text field */ } }
    }
  }
  let lastData = null;
  function repaint() { if (current && lastData) paint(current, lastData); }

  async function show() {
    const my = ++gen;
    clearTimeout(timer);
    try {
      if (!S.me) S.me = await api('/api/me');
    } catch (e) {
      if (my === gen) await door();
      return;
    }
    const page = pick();
    let data;
    try { data = await page.load(); } catch (e) {
      if (my !== gen) return;
      if (e.signin) { await door(); return; }
      root.replaceChildren(...frame(page.id, [h('h1', { class: 'lede' }, 'That could not be opened.'), h('p', { class: 'sub' }, e.message),
        h('p', { class: 'pick' }, h('a', { class: 'btn', href: '#/' }, 'Back to the desk'))]));
      return;
    }
    if (my !== gen) return;
    const moved = current !== null && (!lastData || page.id !== current.id);
    current = page; lastData = data; lastSig = JSON.stringify(data);
    paint(page, data);
    if (moved) window.scrollTo(0, 0);
    document.title = 'SecondPass · ' + S.me.tenant;
    if (page.poll(data)) timer = setTimeout(() => tick(my), 2000);
  }
  async function tick(my) {
    if (my !== gen) return;
    try {
      const data = await current.load();
      if (my !== gen) return;
      const sig = JSON.stringify(data);
      if (sig !== lastSig) { lastSig = sig; lastData = data; paint(current, data); }
      if (current.poll(data)) timer = setTimeout(() => tick(my), 2000);
    } catch (e) {
      if (my === gen) timer = setTimeout(() => tick(my), 5000);
    }
  }

  window.addEventListener('hashchange', () => { window.scrollTo(0, 0); show(); });
  show();
})();
