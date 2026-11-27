// 六场景端到端验收 + 两路重量证据/容器生命周期附加核对。
// 同一份模块同时供：Node 命令行（verify/run.mjs）与 Vue「验收自检」页调用。
// 纯 ESM、零依赖，使用全局 fetch（Node >=18 / 现代浏览器）。

export const DEMO_ACCOUNTS = [
  { username: 'hospital01', password: '123456', label: '医院交接员·王敏（仁和/B）' },
  { username: 'hospital02', password: '123456', label: '医院交接员·周岚' },
  { username: 'kangning01', password: '123456', label: '康宁医院·吴医生（来源/A）' },
  { username: 'transport01', password: '123456', label: '收运员·张强' },
  { username: 'transport02', password: '123456', label: '收运员·李娜' },
  { username: 'plant01', password: '123456', label: '处置厂核实员·陈实' },
  { username: 'plant03', password: '123456', label: '恒盛厂·赵恒（无类别资格）' },
  { username: 'admin', password: 'admin123', label: '管理员' }
]

async function raw(base, method, path, body, token) {
  const headers = {}
  if (body !== undefined) headers['Content-Type'] = 'application/json'
  if (token) headers['Authorization'] = 'Bearer ' + token
  const res = await fetch(base + path, {
    method,
    headers,
    body: body === undefined ? undefined : JSON.stringify(body)
  })
  const text = await res.text()
  let data = null
  if (text) { try { data = JSON.parse(text) } catch { data = { raw: text } } }
  return { status: res.status, ok: res.ok, data }
}

function client(base, token) {
  return {
    token,
    raw: (m, p, b) => raw(base, m, p, b, token),
    get: (p) => raw(base, 'GET', p, undefined, token),
    post: (p, b) => raw(base, 'POST', p, b === undefined ? {} : b, token),
    patch: (p, b) => raw(base, 'PATCH', p, b, token),
    del: (p) => raw(base, 'DELETE', p, undefined, token)
  }
}

function must(r, what) {
  if (!r || !r.ok) {
    throw new Error(`${what}失败：HTTP ${r?.status} ${r?.data?.code ?? ''} ${r?.data?.message ?? ''}`)
  }
  return r.data
}

function fmt(v) {
  if (typeof v === 'number') return String(v)
  try { return JSON.stringify(v) } catch { return String(v) }
}

// ---------- 复用业务编排 ----------

async function sealedBox(H, tag, opts = {}) {
  const { tare = 2, gross = 10 } = opts
  const code = `${tag}${H.R}`.slice(0, 18)
  const seal = `S-${tag}-${H.R}`
  const qr = `${code}#R1`
  must(await H.U.h.post('/api/boxes', { code }), '建箱')
  must(await H.U.h.post(`/api/boxes/${code}/rounds`, { actualTareKg: tare, deviceCode: 'SC-H1' }), '开始轮次')
  must(await H.U.h.post('/api/bags', { sealCode: seal, categoryCode: opts.cat || 'FW-INF' }), '建袋')
  must(await H.U.h.post('/api/scan/claim-bag', { boxQr: qr, sealCode: seal }), '袋码入清单')
  const detail = must(await H.U.h.get(`/api/boxes/${code}`), '查箱')
  must(await H.U.h.post(`/api/box-rounds/${detail.currentRound.id}/seal`,
    { grossKg: gross, deviceCode: 'SC-H1' }), '封箱')
  return { code, seal, qr, tare, gross, net: gross - tare }
}

async function handoverBoxWeight(H, manifestCode, qr, gross) {
  const proposed = must(await H.U.t1.post('/api/weighing/handover-box',
    { manifestCode, boxQr: qr, grossKg: gross, deviceCode: 'SC-T1' }), '录入逐箱复称')
  const confirmed = must(await H.U.h.post(`/api/weighing/${proposed.id}/confirm`, {}), '共同确认重量')
  return confirmed
}

async function manifestWith(H, boxes, { vehicle = 'X-A1201', weigh = true } = {}) {
  const m = must(await H.U.t1.post('/api/manifests', { vehicleCode: vehicle }), '建交接单')
  for (const b of boxes) {
    must(await H.U.t1.post(`/api/manifests/${m.code}/scan`, { scanCode: b.qr }), '扫码入单')
  }
  if (weigh) {
    for (const b of boxes) await handoverBoxWeight(H, m.code, b.qr, b.gross)
  }
  must(await H.U.h.post(`/api/manifests/${m.code}/handover`, {}), '医院确认交车')
  return must(await H.U.t1.get(`/api/manifests/${m.code}`), '查交接单')
}

async function signedSingleBox(H, tag, gross = 10) {
  const b = await sealedBox(H, tag, { tare: 2, gross })
  const m = await manifestWith(H, [b])
  must(await H.U.t1.post(`/api/manifests/${m.code}/arrive`, {}), '到厂登记')
  const pw = must(await H.U.p.post(`/api/manifests/${m.code}/plant-weigh`,
    { readings: [{ boxQr: b.qr, grossKg: gross, deviceCode: 'SC-P1' }] }), '到厂称')
  must(await H.U.p.post(`/api/manifests/${m.code}/intake`,
    { qualOk: true, sealOk: true, note: '资质、封条、重量正常' }), '实接')
  must(await H.U.p.post(`/api/manifests/${m.code}/sign`, { note: '同意签收' }), '签收')
  return { ...b, manifestCode: m.code, plantWeigh: pw }
}

// ---------- 错装案件复用编排 ----------

// 造一个已实接到厂（保管=处置厂、未签收）的多袋箱，袋均为指定类别
async function plantBox(H, tag, seals, cat = 'FW-INF') {
  const code = `ML${tag}${H.R}`.slice(0, 18)
  const qr = `${code}#R1`
  must(await H.U.h.post('/api/boxes', { code }), '建箱')
  must(await H.U.h.post(`/api/boxes/${code}/rounds`, { actualTareKg: 2, deviceCode: 'SC-H1' }), '开始轮次')
  for (const seal of seals) {
    must(await H.U.h.post('/api/bags', { sealCode: seal, categoryCode: cat }), '建袋')
    must(await H.U.h.post('/api/scan/claim-bag', { boxQr: qr, sealCode: seal }), '袋入清单')
  }
  const detail = must(await H.U.h.get(`/api/boxes/${code}`), '查箱')
  const gross = 10 + seals.length
  must(await H.U.h.post(`/api/box-rounds/${detail.currentRound.id}/seal`,
    { grossKg: gross, deviceCode: 'SC-H1' }), '封箱')
  const m = must(await H.U.t1.post('/api/manifests', { vehicleCode: 'X-A1201' }), '建交接单')
  must(await H.U.t1.post(`/api/manifests/${m.code}/scan`, { scanCode: qr }), '扫码入单')
  await handoverBoxWeight(H, m.code, qr, gross)
  must(await H.U.h.post(`/api/manifests/${m.code}/handover`, {}), '医院确认交车')
  must(await H.U.t1.post(`/api/manifests/${m.code}/arrive`, {}), '到厂登记')
  must(await H.U.p.post(`/api/manifests/${m.code}/plant-weigh`,
    { readings: [{ boxQr: qr, grossKg: gross, deviceCode: 'SC-P1' }] }), '到厂核实称')
  must(await H.U.p.post(`/api/manifests/${m.code}/intake`,
    { qualOk: true, sealOk: true, note: '错装核实前置：实接到厂' }), '实接')
  return { code, qr, seals, manifestCode: m.code }
}

// 四方分别提交本方证据
async function misloadEvidence(H, caseCode) {
  const ev = [
    [H.U.kn, 'HOSPITAL_A'], [H.U.h, 'HOSPITAL_B'], [H.U.t1, 'TRANSPORTER'], [H.U.p, 'PLANT']
  ]
  for (const [cli, party] of ev) {
    must(await cli.post(`/api/misload/cases/${caseCode}/evidence`,
      { ownerParty: party, evidenceType: 'ORIGINAL_HANDOVER', title: `${party}原交接/封口/来源材料`, contentNote: '虚构证据' }), `${party}证据`)
  }
}

// 四方批准，厂内更正路径口径含各自法定关键字
async function misloadApprove(H, caseCode, prefix) {
  const scope = {
    HOSPITAL_A: `${prefix}A确认当前委托仅接管对应袋码`,
    HOSPITAL_B: `${prefix}B确认解除对应袋码责任范围，原交接保留`,
    TRANSPORTER: `${prefix}承运方确认历史运送车次路线说明`,
    PLANT: `${prefix}工厂确认厂内保管与更正后再接收`
  }
  for (const [cli, party] of [[H.U.kn, 'HOSPITAL_A'], [H.U.h, 'HOSPITAL_B'], [H.U.t1, 'TRANSPORTER'], [H.U.p, 'PLANT']]) {
    must(await cli.post(`/api/misload/cases/${caseCode}/approve`,
      { party, scopeNote: scope[party] }), `${party}批准`)
  }
}

// ---------- 场景定义 ----------

const SCENARIOS = [
  {
    id: 'two-receivers',
    title: '两人收同一箱：并发确认只有一人成功，保管责任唯一',
    async run(H) {
      const b = await sealedBox(H, 'T1')
      const m1 = must(await H.U.t1.post('/api/manifests', { vehicleCode: 'X-A1201' }), '建单1')
      const m2 = must(await H.U.t2.post('/api/manifests', { vehicleCode: 'X-A1202' }), '建单2')
      const s1 = await H.U.t1.post(`/api/manifests/${m1.code}/scan`, { scanCode: b.qr })
      const s2 = await H.U.t2.post(`/api/manifests/${m2.code}/scan`, { scanCode: b.qr })
      H.check(s1.ok && s2.ok, '两名收运员都能扫到同一已封箱并形成待确认清单（冲突在确认时裁决）',
        `scan1=${s1.status} scan2=${s2.status} ${s2.data?.message ?? ''}`)
      must(await H.U.t1.post(`/api/manifests/${m1.code}/submit`, {}), '提交1')
      must(await H.U.t2.post(`/api/manifests/${m2.code}/submit`, {}), '提交2')

      const [r1, r2] = await Promise.all([
        H.U.h.post(`/api/manifests/${m1.code}/handover`, {}),
        H.U.h.post(`/api/manifests/${m2.code}/handover`, {})
      ])
      const ok = [r1, r2].filter(r => r.ok)
      const bad = [r1, r2].find(r => !r.ok)
      H.eq(ok.length, 1, '并发医院确认后恰好一单交接成功')
      H.eq(bad?.status, 409, '失败方返回 409 冲突')
      H.check(['BOX_ALREADY_HANDED', 'MANIFEST_ALREADY_HANDED'].includes(bad?.data?.code),
        '失败错误码为箱/单已交接', bad?.data?.code)

      const winner = ok[0].data
      const loserCode = r1.ok ? m2.code : m1.code
      const loserUser = r1.ok ? H.U.t2 : H.U.t1
      const winnerName = winner.transporterName

      const track = must(await H.U.pub.get(`/api/track/${b.seal}`), '公开追踪')
      H.eq(track.custodian?.party, 'TRANSPORTER', '封口码追踪：当前保管方=收运方')
      H.eq(track.custodian?.person, winnerName, '保管人=成功交接单的收运员（不存在两个保管人）')

      const box = must(await H.U.h.get(`/api/boxes/${b.code}`), '箱详情')
      const handoverEvents = box.custodyEvents.filter(e => e.action === 'CUSTODY_HANDOVER')
      H.eq(handoverEvents.length, 1, '该箱只产生一条交车保管转移事件')

      const cancel = await loserUser.post(`/api/manifests/${loserCode}/cancel`, {})
      H.check(cancel.ok, '未抢到的收运员可作废自己的冲突单', cancel.data?.message ?? '')

      const mt = must(await H.U.pub.get(`/api/track/${winner.code}`), '单追踪')
      H.check(mt.nextSteps.some(s => s.code === 'REGISTER_ARRIVAL'),
        '成功收运员下一步=登记到厂', mt.nextSteps.map(s => s.code).join(','))
    }
  },

  {
    id: 'pallet-missing-box',
    title: '合托缺一箱：阻止完整合称、挂缺箱差异、禁止按袋数摊造，改逐箱/另单办理',
    async run(H) {
      const c1 = await sealedBox(H, 'M1', { tare: 2, gross: 10 })
      const c2 = await sealedBox(H, 'M2', { tare: 3, gross: 15 })
      const palletCode = `MX${H.R}`.slice(0, 12)
      must(await H.U.h.post('/api/pallets', { code: palletCode, tareKg: 4 }), '建托盘')
      const m = must(await H.U.t1.post('/api/manifests', { vehicleCode: 'X-A1201' }), '建单')
      const load = must(await H.U.t1.post(`/api/manifests/${m.code}/pallet-load`,
        { palletCode, boxQrs: [c1.qr, c2.qr] }), '建封托清单')
      must(await H.U.t1.post(`/api/manifests/${m.code}/scan`, { scanCode: c1.qr }), '只扫到 C1')
      must(await H.U.p.post(`/api/pallet-loads/${load.id}/scan`, { boxQr: c1.qr }), '托扫 C1')

      // 物理上只有 C1 在托：毛重 = 托4 + C1毛10 = 14
      const pw = must(await H.U.t1.post('/api/weighing/pallet',
        { loadId: load.id, grossKg: 14, deviceCode: 'SC-T1' }), '录入合称')
      const cf = must(await H.U.h.post(`/api/weighing/${pw.id}/confirm`, {}), '合称确认结果')
      H.eq(cf.blocked, true, '清单缺一箱时共同确认被阻止')
      H.eq(cf.code, 'PALLET_LIST_INCOMPLETE', '返回 PALLET_LIST_INCOMPLETE')
      const discCode = cf.discrepancy?.code
      H.check(!!discCode && cf.discrepancy.type === 'MISSING_BOX', '生成 MISSING_BOX 未结差异', discCode)
      H.check(JSON.stringify(cf.missingQrs || []).includes(c2.code), '缺失项明确指向第二箱',
        JSON.stringify(cf.missingQrs))

      const fab = await H.U.p.post(`/api/discrepancies/${discCode}/resolve`,
        { resolutionType: 'ALLOCATE_BY_BAG_RATIO', note: '按袋数摊一下' })
      H.eq(fab.status, 400, '按袋数比例摊造每箱净重的请求被拒绝')
      H.eq(fab.data?.code, 'FABRICATION_FORBIDDEN', '错误码 FABRICATION_FORBIDDEN')

      const c2Detail = must(await H.U.h.get(`/api/boxes/${c2.code}`), 'C2详情')
      const joint = c2Detail.currentRound.weights.filter(w => w.stage === 'HANDOVER_JOINT')
      H.eq(joint.length, 0, '没有为缺失箱制造任何交接复称重量')
      const loadNow = must(await H.U.p.get(`/api/pallet-loads/${load.id}`), '托详情')
      H.check(loadNow.recognizedTotalNetKg == null, '不完整托没有认可总净重')

      // 现场路径：在托的 C1 改逐箱复称并随本单交接；C2 仍在医院
      const w1 = await handoverBoxWeight(H, m.code, c1.qr, 10)
      H.eq(w1.code, 'WEIGHT_EFFECTIVE', 'C1 逐箱复称有效，认可净重 8kg')
      must(await H.U.h.post(`/api/manifests/${m.code}/handover`, {}), 'C1单交接')
      const t1 = must(await H.U.pub.get(`/api/track/${c1.code}`), 'C1追踪')
      const t2 = must(await H.U.pub.get(`/api/track/${c2.code}`), 'C2追踪')
      H.eq(t1.custodian.party, 'TRANSPORTER', 'C1 保管已转收运方')
      H.eq(t2.custodian.party, 'HOSPITAL', '未交的 C2 保管仍在医院（责任不被合称裹挟）')

      // C2 找到后另单交接
      const m2 = await manifestWith(H, [c2], { vehicle: 'X-A1202' })
      H.eq(m2.status, 'HANDED_OVER', 'C2 另单完成交接')
      const resolved = await H.U.p.post(`/api/discrepancies/${discCode}/resolve`,
        { resolutionType: 'BOX_HANDLED_SEPARATELY', note: `缺箱已找到并经 ${m2.code} 另单交接` })
      H.eq(resolved.data?.status, 'RESOLVED', '缺箱差异凭另办交接单号结案')
    }
  },

  {
    id: 'plant-short-2kg',
    title: '到厂少 2 千克：厂内待核、禁止退回在途、补称后认可 18kg 再签收',
    async run(H) {
      const a = await sealedBox(H, 'P1', { tare: 2, gross: 10 })
      const b = await sealedBox(H, 'P2', { tare: 3, gross: 15 })
      const palletCode = `PY${H.R}`.slice(0, 12)
      must(await H.U.h.post('/api/pallets', { code: palletCode, tareKg: 4 }), '托盘')
      const m = must(await H.U.t1.post('/api/manifests', { vehicleCode: 'X-A1201' }), '建单')
      for (const x of [a, b]) must(await H.U.t1.post(`/api/manifests/${m.code}/scan`, { scanCode: x.qr }), '扫码')
      const load = must(await H.U.t1.post(`/api/manifests/${m.code}/pallet-load`,
        { palletCode, boxQrs: [a.qr, b.qr] }), '封托')
      must(await H.U.p.post(`/api/pallet-loads/${load.id}/scan`, { boxQr: a.qr }), '扫A')
      must(await H.U.p.post(`/api/pallet-loads/${load.id}/scan`, { boxQr: b.qr }), '扫B')
      const pw = must(await H.U.t1.post('/api/weighing/pallet',
        { loadId: load.id, grossKg: 29, deviceCode: 'SC-T1' }), '合托毛重29')
      const cf = must(await H.U.h.post(`/api/weighing/${pw.id}/confirm`, {}), '确认合称')
      H.eq(cf.code, 'WEIGHT_EFFECTIVE', '完整一托合称有效')
      H.eq(Number(cf.weight.netKg), 20, '合托认可总净重 = 29-4-(2+3) = 20kg')
      must(await H.U.h.post(`/api/manifests/${m.code}/handover`, {}), '交车')
      must(await H.U.t1.post(`/api/manifests/${m.code}/arrive`, {}), '到厂')

      // 到厂逐箱核实：C1 毛 9（净7）、C2 毛 14（净11）→ 合计18，少2
      const plant = must(await H.U.p.post(`/api/manifests/${m.code}/plant-weigh`, {
        readings: [
          { boxQr: a.qr, grossKg: 9, deviceCode: 'SC-P1' },
          { boxQr: b.qr, grossKg: 14, deviceCode: 'SC-P1' }
        ]
      }), '到厂核实称')
      H.eq(Number(plant.plantTotalNetKg), 18, '到厂核实合计净重 18kg')
      H.eq(Number(plant.diffKg), -2, '与交接认可总量差 -2kg')
      H.check(plant.diffKg !== undefined && Math.abs(Number(plant.diffKg)) > 0.5 && !!plant.discrepancy,
        '绝对值超过 0.5kg 阈值，自动挂重量差异')
      const discCode = plant.discrepancy.code

      const intake = must(await H.U.p.post(`/api/manifests/${m.code}/intake`,
        { qualOk: true, sealOk: true, note: '实物已卸入厂内' }), '实接')
      H.eq(intake.status, 'IN_PLANT_PENDING_CHECK', '已实接但差异未结 → 厂内待核')

      const track = must(await H.U.pub.get(`/api/track/${m.code}`), '追踪')
      H.eq(track.custodian.party, 'PLANT', '保管责任已到处置厂')
      H.eq(track.status, 'IN_PLANT_PENDING_CHECK', '公开查询显示厂内待核')
      H.check(track.openDiscrepancies.some(d => d.code === discCode), '公开可查未结的 -2kg 差异')
      const codes = track.nextSteps.map(s => s.code)
      H.check(codes.includes('SUPPLEMENT_WEIGH_RESOLVE'), '处置厂下一步=补称并结案')
      H.check(codes.includes('JOIN_REWEIGH'), '收运方下一步=到场共同复称')
      H.check(codes.includes('NO_RETURN_IN_TRANSIT'), '明确提示不能退回在途')
      const signStep = track.nextSteps.find(s => s.code === 'SIGN_AFTER_RESOLVED')
      H.check(signStep && signStep.enabled === false, '差异未结时签收动作禁用并说明原因')

      const back = await H.U.t1.post(`/api/manifests/${m.code}/return-to-transit`, {})
      H.eq(back.status, 409, '退回在途请求被拒绝（409）')
      H.eq(back.data?.code, 'RETURN_IN_TRANSIT_FORBIDDEN', '错误码 RETURN_IN_TRANSIT_FORBIDDEN')

      must(await H.U.p.post(`/api/discrepancies/${discCode}/supplement-weigh`, {
        readings: [
          { boxQr: a.qr, grossKg: 9, deviceCode: 'SC-P2' },
          { boxQr: b.qr, grossKg: 14, deviceCode: 'SC-P2' }
        ],
        note: '双方在场补称'
      }), '补称')
      const resolved = must(await H.U.p.post(`/api/discrepancies/${discCode}/resolve`,
        { resolutionType: 'ACCEPT_MEASURED' }), '按实测结案')
      H.eq(resolved.status, 'RESOLVED', '重量差异结案')

      const after = must(await H.U.p.get(`/api/manifests/${m.code}`), '结案后单据')
      H.eq(Number(after.totalRecognizedNetKg), 18, '认可重量更新为实测 18kg')
      H.eq(after.weightBasis, 'PLANT_ADJUSTED', '重量基准标记为补称后厂调，不回改历史证据')
      H.eq(after.status, 'READY_TO_SIGN', '差异清零后转为待签收')
      const signed = must(await H.U.p.post(`/api/manifests/${m.code}/sign`, { note: '补称后签收' }), '签收')
      H.eq(signed.status, 'SIGNED', '处置厂完成签收')
    }
  },

  {
    id: 'duplicate-bag',
    title: '袋码跨箱重复：同一封口码不能进入两个当前有效清单',
    async run(H) {
      const x = await sealedBox(H, 'D1')
      const code2 = `D2${H.R}`.slice(0, 18)
      must(await H.U.h.post('/api/boxes', { code: code2 }), '建第二箱')
      must(await H.U.h.post(`/api/boxes/${code2}/rounds`, { actualTareKg: 3 }), '第二箱轮次')
      const dup = await H.U.h.post('/api/scan/claim-bag',
        { boxQr: `${code2}#R1`, sealCode: x.seal })
      H.eq(dup.status, 409, '跨箱重复袋码返回 409')
      H.eq(dup.data?.code, 'BAG_ALREADY_IN_LIST', '错误码 BAG_ALREADY_IN_LIST')
      H.eq(dup.data?.currentBoxCode, x.code, '错误体指明该袋当前所在箱')
      const bag = must(await H.U.h.get(`/api/bags/${x.seal}`), '查袋')
      H.eq(bag.currentBoxCode, x.code, '袋码当前有效清单唯一')
    }
  },

  {
    id: 'weight-revision',
    title: '旧称量修订：新增版本而非覆盖，历史读数保留、认可重量更新',
    async run(H) {
      const b = await sealedBox(H, 'V1', { tare: 2, gross: 10 })
      const m = must(await H.U.t1.post('/api/manifests', { vehicleCode: 'X-A1201' }), '建单')
      must(await H.U.t1.post(`/api/manifests/${m.code}/scan`, { scanCode: b.qr }), '扫码')
      const cf = await handoverBoxWeight(H, m.code, b.qr, 10)
      const wid = cf.weight.id
      H.eq(Number(cf.weight.netKg), 8, '初次复称认可净重 8kg')

      const rev = must(await H.U.h.post(`/api/weighing/${wid}/revise`,
        { grossKg: 10.4, reason: '旧秤读数抄录误差，仪表校准后修订' }), '修订')
      H.eq(rev.status, 'EFFECTIVE', '容差内修订版本生效（差 +0.4kg ≤ 0.5）')
      H.eq(rev.version, 2, '生成第 2 版，而不是覆盖第 1 版')
      H.eq(Number(rev.netKg), 8.4, '修订后净重 8.4kg')

      const detail = must(await H.U.h.get(`/api/boxes/${b.code}`), '箱详情')
      const chain = detail.currentRound.weights.filter(w => w.stage === 'HANDOVER_JOINT')
      H.eq(chain.length, 2, '交接复称存在两个版本，旧记录未被删除')
      const v1 = chain.find(w => w.version === 1)
      const v2 = chain.find(w => w.version === 2)
      H.eq(v1.status, 'SUPERSEDED', '旧版本标记为 SUPERSEDED 留痕')
      H.eq(Number(v1.grossKg), 10, '旧版本毛重仍为原始 10kg（真实历史保留）')
      H.eq(v2.status, 'EFFECTIVE', '新版本为当前有效')
      H.eq(Number(detail.currentRound.recognizedNetKg), 8.4, '分箱认可重量=修订后 8.4kg')
    }
  },

  {
    id: 'receipt-lost',
    title: '处置回执丢失/撤回：委托不能结束，新增复核任务，历史回执与交接事实保留',
    async run(H) {
      const b = await signedSingleBox(H, 'R1')
      const bc = must(await H.U.p.post('/api/disposal-batches', { manifestCodes: [b.manifestCode] }), '组批').code
      must(await H.U.p.post(`/api/disposal-batches/${bc}/perform`,
        { deviceCode: 'DISP-1', method: '高温蒸煮（虚构工艺）' }), '处置模拟')
      const r1 = must(await H.U.p.post(`/api/disposal-batches/${bc}/issue-receipt`, {}), '签发回执1')
      let md = must(await H.U.p.get(`/api/manifests/${b.manifestCode}`), '单')
      H.eq(md.mandate.status, 'COMPLETED', '有效回执 → 委托结束 COMPLETED')

      const lost = must(await H.U.p.post(`/api/receipts/${r1.code}/lose`,
        { reason: '模拟器：回执纸质联在传递中丢失' }), '回执丢失')
      H.eq(lost.receipt.status, 'LOST', '原回执标记 LOST 但保留行')
      H.eq(lost.reviewTask.status, 'OPEN', '丢失自动新增 OPEN 复核任务')
      md = must(await H.U.p.get(`/api/manifests/${b.manifestCode}`), '单2')
      H.eq(md.mandate.status, 'REVIEW_REQUIRED', '回执失效后委托回到 REVIEW_REQUIRED，不能结束')
      const tr = must(await H.U.pub.get(`/api/track/${b.manifestCode}`), '追踪')
      H.check(tr.nextSteps.some(s => s.code === 'REISSUE_RECEIPT_HANDLE_REVIEW'),
        '处置厂下一步=补开回执并办结复核')

      const r2 = must(await H.U.p.post(`/api/disposal-batches/${bc}/issue-receipt`, {}), '补开回执2')
      H.eq(r2.status, 'VALID', '补开新回执 VALID')
      must(await H.U.p.post(`/api/review-tasks/${lost.reviewTask.code}/handle`,
        { note: `已补开回执 ${r2.code}` }), '办结丢失复核')
      md = must(await H.U.p.get(`/api/manifests/${b.manifestCode}`), '单3')
      H.eq(md.mandate.status, 'COMPLETED', '新有效回执使委托重新结束')

      const wd = must(await H.U.p.post(`/api/receipts/${r2.code}/withdraw`,
        { reason: '模拟器：监管端要求撤回该回执' }), '撤回')
      H.eq(wd.receipt.status, 'WITHDRAWN', '回执2 标记 WITHDRAWN')
      H.eq(wd.reviewTask.taskType, 'RECEIPT_WITHDRAWN', '撤回同样新增复核任务')
      md = must(await H.U.p.get(`/api/manifests/${b.manifestCode}`), '单4')
      H.eq(md.mandate.status, 'REVIEW_REQUIRED', '再次失去有效回执 → 委托复核中')
      const r3 = must(await H.U.p.post(`/api/disposal-batches/${bc}/issue-receipt`, {}), '补开回执3')
      must(await H.U.p.post(`/api/review-tasks/${wd.reviewTask.code}/handle`,
        { note: `撤回事项复核完毕，以 ${r3.code} 为准` }), '办结撤回复核')

      const receipts = must(await H.U.p.get(`/api/receipts?batchCode=${bc}`), '回执历史')
      H.eq(receipts.length, 3, '三张回执全部保留（丢失/撤回不删历史）')
      H.deepEq(receipts.map(r => r.status), ['LOST', 'WITHDRAWN', 'VALID'], '回执状态历史顺序')

      const box = must(await H.U.h.get(`/api/boxes/${b.code}`), '箱')
      H.eq(box.custodyEvents.filter(e => e.action === 'CUSTODY_HANDOVER').length, 1,
        '回执反复失效不改变真实交接事实（交车事件仍只有一条）')
      md = must(await H.U.p.get(`/api/manifests/${b.manifestCode}`), '最终单')
      H.check(!!md.handedAt && !!md.signedAt, '交接/签收时间事实仍在')
      H.eq(md.mandate.status, 'COMPLETED', '最终有效回执对应批次 → 委托结束')
    }
  },

  {
    id: 'weight-routes-example',
    title: '题例 C1/C2/P1：两路净重均 20kg，但称量次数与分箱证据不同，且不重复累计',
    async run(H) {
      // 路线 A：逐箱复称（孪生箱 EA1/EA2）
      const a1 = await sealedBox(H, 'A1', { tare: 2, gross: 10 })
      const a2 = await sealedBox(H, 'A2', { tare: 3, gross: 15 })
      const ma = must(await H.U.t1.post('/api/manifests', { vehicleCode: 'X-A1201' }), 'A单')
      for (const x of [a1, a2]) must(await H.U.t1.post(`/api/manifests/${ma.code}/scan`, { scanCode: x.qr }), '扫')
      await handoverBoxWeight(H, ma.code, a1.qr, 10)
      await handoverBoxWeight(H, ma.code, a2.qr, 15)
      const da = must(await H.U.t1.get(`/api/manifests/${ma.code}`), 'A单详情')
      const boxRecords = da.weights.filter(w => w.stage === 'HANDOVER_JOINT' && w.mode === 'BOX_DIRECT' && w.status === 'EFFECTIVE')
      H.eq(boxRecords.length, 2, '逐箱路：2 次有效交接称量')
      H.deepEq(boxRecords.map(w => Number(w.netKg)).sort((x, y) => x - y), [8, 12],
        '逐箱保留各箱净重 8 / 12kg')
      H.eq(Number(da.totalRecognizedNetKg), 20, '逐箱路合计认可净重 20kg')
      H.eq(da.weightBasis, 'BOX_DIRECT', '重量基准 BOX_DIRECT')

      // 路线 B：合托合称（孪生箱 EB1/EB2 + 托盘皮重4，毛重29）
      const b1 = await sealedBox(H, 'B1', { tare: 2, gross: 10 })
      const b2 = await sealedBox(H, 'B2', { tare: 3, gross: 15 })
      const palletCode = `EP${H.R}`.slice(0, 12)
      must(await H.U.h.post('/api/pallets', { code: palletCode, tareKg: 4 }), '托盘')
      const mb = must(await H.U.t1.post('/api/manifests', { vehicleCode: 'X-A1202' }), 'B单')
      for (const x of [b1, b2]) must(await H.U.t1.post(`/api/manifests/${mb.code}/scan`, { scanCode: x.qr }), '扫')
      const load = must(await H.U.t1.post(`/api/manifests/${mb.code}/pallet-load`,
        { palletCode, boxQrs: [b1.qr, b2.qr] }), '封托')
      must(await H.U.p.post(`/api/pallet-loads/${load.id}/scan`, { boxQr: b1.qr }), '扫1')
      must(await H.U.p.post(`/api/pallet-loads/${load.id}/scan`, { boxQr: b2.qr }), '扫2')
      const pw = must(await H.U.t1.post('/api/weighing/pallet',
        { loadId: load.id, grossKg: 29 }), '合称')
      const cf = must(await H.U.h.post(`/api/weighing/${pw.id}/confirm`, {}), '确认')
      H.eq(cf.code, 'WEIGHT_EFFECTIVE', '合托路确认有效')
      H.eq(Number(cf.weight.tareBoxKg), 5, '合称扣减各箱实际空箱重之和 2+3=5kg（只扣一次）')
      H.eq(Number(cf.weight.tarePalletKg), 4, '合称另扣托盘皮重 4kg（只扣一次）')
      H.eq(Number(cf.weight.netKg), 20, '合托路净重 29-5-4=20kg')
      const db = must(await H.U.t1.get(`/api/manifests/${mb.code}`), 'B单详情')
      const palletRecords = db.weights.filter(w => w.stage === 'HANDOVER_JOINT' && w.mode === 'PALLET_COMBINED' && w.status === 'EFFECTIVE')
      H.eq(palletRecords.length, 1, '合托路：仅 1 次有效交接称量')
      H.eq(db.weightBasis, 'PALLET_COMBINED', '重量基准 PALLET_COMBINED')
      H.eq(Number(db.totalRecognizedNetKg), 20, '合托路认可总净重也是 20kg（不会把箱/托重复累计成 40）')
      for (const x of [b1, b2]) {
        const detail = must(await H.U.h.get(`/api/boxes/${x.code}`), 'B箱')
        H.eq(detail.currentRound.weights.filter(w => w.stage === 'HANDOVER_JOINT' && w.mode === 'BOX_DIRECT').length,
          0, '合托路没有伪造分箱复称证据：' + x.code)
      }
    }
  },

  {
    id: 'container-lifecycle',
    title: '空箱取回只进待清洁区；清洁后新轮次生效，旧轮 QR 不能领新袋',
    async run(H) {
      const b = await signedSingleBox(H, 'L1')
      const ret = must(await H.U.t1.post(`/api/manifests/${b.manifestCode}/return-empties`, {}), '空箱取回')
      H.check(ret.boxCodes.includes(b.code), '回送记录包含该箱')
      let detail = must(await H.U.h.get(`/api/boxes/${b.code}`), '取回后箱')
      H.eq(detail.status, 'PENDING_CLEANING', '空箱状态=待清洁区，而非可直接复用')

      const startEarly = await H.U.h.post(`/api/boxes/${b.code}/rounds`, { actualTareKg: 2 })
      H.eq(startEarly.status, 409, '待清洁箱直接开新轮被拒绝')
      H.eq(startEarly.data?.code, 'BOX_PENDING_CLEANING', '错误码 BOX_PENDING_CLEANING')

      const cleaned = must(await H.U.h.post(`/api/boxes/${b.code}/clean`,
        { newTareKg: 2.1, deviceCode: 'SC-H1' }), '清洁确认')
      H.eq(cleaned.status, 'AVAILABLE_CLEAN', '清洁并称重新皮重后才恢复可用')

      const r2 = must(await H.U.h.post(`/api/boxes/${b.code}/rounds`, { actualTareKg: 2.1 }), '新轮次')
      H.eq(r2.roundNo, 2, '新封装轮次=2，QR 为 ' + r2.qrCode)

      const newSeal = `SN-${H.R}`
      must(await H.U.h.post('/api/bags', { sealCode: newSeal }), '新袋')
      const oldQr = await H.U.h.post('/api/scan/claim-bag',
        { boxQr: `${b.code}#R1`, sealCode: newSeal })
      H.eq(oldQr.status, 409, '用旧轮次 QR 领新袋被拒绝')
      H.eq(oldQr.data?.code, 'OLD_ROUND_QR', '错误码 OLD_ROUND_QR')

      const newQr = await H.U.h.post('/api/scan/claim-bag',
        { boxQr: `${b.code}#R2`, sealCode: newSeal })
      H.check(newQr.ok, '用本轮 QR（' + b.code + '#R2）可正常领取新袋', newQr.data?.message ?? '')
    }
  },

  {
    id: 'misload-single-a-correction',
    title: '错装·单一A来源箱：四方补证→核实→厂内责任更正换发委托，原B交接保留、B可撤回、结清解冻',
    async run(H) {
      const seal = `ML9-${H.R}`
      const b = await plantBox(H, 'S9', [seal])
      // 建案即冻结；不能改个编号当交接正确
      const mc = must(await H.U.p.post('/api/misload/cases',
        { boxCode: b.code, claimedOrgCode: 'YY-KN', description: '康宁袋误挂仁和联单' }), '建错装案')
      H.eq(mc.status, 'OPEN', '建案后状态 OPEN')
      H.eq(mc.frozen, true, '建案即刻冻结后续处置')
      const dup = await H.U.p.post('/api/misload/cases', { boxCode: b.code, claimedOrgCode: 'YY-KN' })
      H.eq(dup.status, 409, '两案同时认领同袋被拒绝')
      H.eq(dup.data?.code, 'MISLOAD_BAG_ALREADY_CLAIMED', '错误码 MISLOAD_BAG_ALREADY_CLAIMED')
      const sameOrg = await H.U.p.post('/api/misload/cases', { boxCode: b.code, claimedOrgCode: 'YY-RH' })
      H.eq(sameOrg.status, 400, '主张机构=联单机构不构成错装')
      H.eq(sameOrg.data?.code, 'SAME_ORG_NO_MISLOAD', '错误码 SAME_ORG_NO_MISLOAD')
      const signFrozen = await H.U.p.post(`/api/manifests/${b.manifestCode}/sign`, {})
      H.eq(signFrozen.status, 409, '冻结期间签收被拦截')
      H.eq(signFrozen.data?.code, 'MISLOAD_PACKAGE_FROZEN', '错误码 MISLOAD_PACKAGE_FROZEN')

      // 证据不足不能核实
      const earlyVerify = await H.U.p.post(`/api/misload/cases/${mc.code}/verify`,
        { sealIntact: true, bags: [{ sealCode: seal, actualOrgCode: 'YY-KN', sourceConfirmed: true }] })
      H.eq(earlyVerify.status, 409, '四方证据不齐时核实被拒绝')
      H.eq(earlyVerify.data?.code, 'EVIDENCE_INCOMPLETE', '错误码 EVIDENCE_INCOMPLETE')

      await misloadEvidence(H, mc.code)
      // 签署中封口证据更换：旧版 SUPERSEDED 留痕，且不能替换他方证据
      let detail = must(await H.U.p.get(`/api/misload/cases/${mc.code}`), '查案件')
      const plantEv = detail.evidences.find(e => e.ownerParty === 'PLANT')
      const replaced = must(await H.U.p.post(`/api/misload/cases/${mc.code}/evidence`, {
        ownerParty: 'PLANT', evidenceType: 'SEAL_PHOTO_REPLACEMENT', title: '签署中更换的封口照片',
        supersedesCode: plantEv.code
      }), '换版封口证据')
      const oldEv = replaced.evidences.find(e => e.code === plantEv.code)
      H.eq(oldEv.status, 'SUPERSEDED', '被换版的旧封口证据保留为 SUPERSEDED')
      const aEv = replaced.evidences.find(e => e.ownerParty === 'HOSPITAL_A').code
      const cross = await H.U.p.post(`/api/misload/cases/${mc.code}/evidence`,
        { ownerParty: 'PLANT', evidenceType: 'OTHER', title: 'x', supersedesCode: aEv })
      H.eq(cross.status, 403, '不能替换其他当事方保存的证据')
      H.eq(cross.data?.code, 'EVIDENCE_PARTY_MISMATCH', '错误码 EVIDENCE_PARTY_MISMATCH')

      const v = must(await H.U.p.post(`/api/misload/cases/${mc.code}/verify`, {
        sealIntact: true,
        bags: [{ sealCode: seal, actualOrgCode: 'YY-KN', sourceConfirmed: true, conflict: false }],
        note: '袋码与康宁来源材料一致'
      }), '核实')
      H.eq(v.composition, 'SINGLE_A', '核实为单一 A 来源箱')
      H.eq(v.evidenceSufficient, true, '证据充分')
      H.eq(v.eligibility.plantCategoryQualified, true, '绿源厂具备 FW-INF 类别服务资格')

      must(await H.U.p.post(`/api/misload/cases/${mc.code}/remedy`, {
        remedyType: 'ON_SITE_CORRECTION',
        currentMandateNote: 'A确认当前委托仅接管对应袋码',
        releasedScopeNote: 'B确认解除对应袋码责任范围',
        plantCustodyNote: '工厂确认厂内保管',
        transportHistoryNote: '承运方确认历史运送说明'
      }), '选择厂内更正')
      const badScope = await H.U.kn.post(`/api/misload/cases/${mc.code}/approve`,
        { party: 'HOSPITAL_A', scopeNote: '随便签一下' })
      H.eq(badScope.status, 400, '厂内更正 A 批准缺「委托」口径被拒绝')

      await misloadApprove(H, mc.code, '厂内更正')
      // B 撤回同意 → 执行被阻止 → 重新批准后才可办理
      must(await H.U.h.post(`/api/misload/cases/${mc.code}/withdraw`,
        { party: 'HOSPITAL_B', scopeNote: 'B临时撤回' }), 'B撤回同意')
      const execDuringWithdraw = await H.U.p.post(`/api/misload/cases/${mc.code}/execute-correction`, {})
      H.eq(execDuringWithdraw.status, 409, 'B撤回后四方批准不齐，不能执行更正')
      H.eq(execDuringWithdraw.data?.code, 'APPROVAL_INCOMPLETE', '错误码 APPROVAL_INCOMPLETE')
      must(await H.U.h.post(`/api/misload/cases/${mc.code}/approve`,
        { party: 'HOSPITAL_B', scopeNote: 'B重新确认解除对应袋码责任范围，原交接保留' }), 'B重新批准')

      const corrected = must(await H.U.p.post(`/api/misload/cases/${mc.code}/execute-correction`, {}), '厂内更正')
      H.eq(corrected.status, 'CORRECTED', '厂内更正完成')
      H.check(!!corrected.newMandateCode, '换发新领取依据/委托号 ' + corrected.newMandateCode)
      H.deepEq(corrected.reissues[0].bagSealCodes, [seal], 'A 新委托只接管对应袋码')
      const bag = must(await H.U.h.get(`/api/bags/${seal}`), '查袋归属')
      H.eq(bag.hospitalOrgId, 2, '袋归属更正为康宁医院（机构 id=2）')
      const md = must(await H.U.p.get(`/api/manifests/${b.manifestCode}`), '查原B联单')
      H.eq(md.mandate.status, 'CORRECTED_STOPPED', '旧 B 委托停止新动作但行保留')

      const closeEarly = await H.U.p.post(`/api/misload/cases/${mc.code}/close`, { note: 'x' })
      H.eq(closeEarly.status, 409, '未工厂再接收不能结清')
      H.eq(closeEarly.data?.code, 'REACCEPT_REQUIRED', '错误码 REACCEPT_REQUIRED')
      must(await H.U.p.post(`/api/misload/cases/${mc.code}/reaccept`, { note: '更正后再接收' }), '工厂再接收')
      const boxAfter = must(await H.U.h.get(`/api/boxes/${b.code}`), '查箱解冻')
      H.check(boxAfter.status !== 'MISLOAD_FROZEN', '再接收后解除冻结，实际状态 ' + boxAfter.status)
      must(await H.U.p.post(`/api/misload/cases/${mc.code}/close`, { note: '厂内更正路径结清' }), '结清')

      // 原 B 交接不删除：时间线仍含原始交车事件与更正引用（联单追踪汇集箱+单事件）
      const tr = must(await H.U.pub.get(`/api/track/${b.manifestCode}`), '公开追踪联单')
      const actions = tr.timeline.map(e => e.action)
      H.check(actions.includes('CUSTODY_HANDOVER'), '原 B 交接交车事件保留不删')
      H.check(actions.includes('MANDATE_CORRECTION_REFERENCED'), '原交接标明被更正案件引用')
      H.check(actions.includes('MISLOAD_CORRECTED'), '留有厂内更正事件')
      const boxTr = must(await H.U.pub.get(`/api/track/${b.code}`), '公开追踪箱')
      H.eq(boxTr.misloadFrozen, false, '结清再接收后箱不再冻结')
    }
  },

  {
    id: 'misload-transfer-rehand',
    title: '错装·原封转运重交：中转点许可/容量校验、两段运输物理移动、重复/迟到退回回执拒收',
    async run(H) {
      const seal = `ML10-${H.R}`
      const b = await plantBox(H, 'T10', [seal])
      const mc = must(await H.U.p.post('/api/misload/cases', { boxCode: b.code, claimedOrgCode: 'YY-KN' }), '建案')
      await misloadEvidence(H, mc.code)
      must(await H.U.p.post(`/api/misload/cases/${mc.code}/verify`, {
        sealIntact: true,
        bags: [{ sealCode: seal, actualOrgCode: 'YY-KN', sourceConfirmed: true, conflict: false }]
      }), '核实')

      // 随题资料：只能转 A 指定且许可有效、类别适配、容量足够的中转点
      const suspended = await H.U.p.post(`/api/misload/cases/${mc.code}/remedy`,
        { remedyType: 'TRANSFER_REHAND', transferPointCode: 'ZD-OLD01' })
      H.eq(suspended.status, 409, '许可暂停中转点被拒绝')
      H.eq(suspended.data?.code, 'TRANSFER_POINT_PERMIT_INVALID', '错误码 TRANSFER_POINT_PERMIT_INVALID')
      const full = await H.U.p.post(`/api/misload/cases/${mc.code}/remedy`,
        { remedyType: 'TRANSFER_REHAND', transferPointCode: 'ZD-FULL01' })
      H.eq(full.status, 409, '容量不足中转点被拒绝')
      H.eq(full.data?.code, 'TRANSFER_POINT_CAPACITY_FULL', '错误码 TRANSFER_POINT_CAPACITY_FULL')
      must(await H.U.p.post(`/api/misload/cases/${mc.code}/remedy`,
        { remedyType: 'TRANSFER_REHAND', transferPointCode: 'ZD-KN01' }), '选合格中转点')

      const earlyDepart = await H.U.p.post(`/api/misload/cases/${mc.code}/depart`, { driverName: '张强' })
      H.eq(earlyDepart.status, 409, '四方批准未齐不能离厂')
      await misloadApprove(H, mc.code, '转运路径')
      must(await H.U.p.post(`/api/misload/cases/${mc.code}/depart`, { driverName: '张强', note: '第一段运输' }), '原封离厂')
      const inTransit = must(await H.U.h.get(`/api/boxes/${b.code}`), '查箱在途')
      H.eq(inTransit.custodyParty, 'TRANSPORTER', '第一段运输后保管方=承运方')

      const d = must(await H.U.p.get(`/api/misload/cases/${mc.code}`), '查重交单')
      const rhCode = d.rehandovers[0].code
      const r1 = await H.U.t1.post(`/api/misload/rehandovers/${rhCode}/return-receipt`,
        { returnReceiptCode: `RCP-${H.R}-1`, driverName: '旧司机' })
      H.check(r1.ok, '首次退回回执可登记')
      const dup = await H.U.t1.post(`/api/misload/rehandovers/${rhCode}/return-receipt`,
        { returnReceiptCode: `RCP-${H.R}-1`, driverName: '旧司机' })
      H.eq(dup.status, 409, '旧司机重复退回回执被拒收')
      H.eq(dup.data?.code, 'DUPLICATE_RETURN_RECEIPT', '错误码 DUPLICATE_RETURN_RECEIPT')

      must(await H.U.p.post(`/api/misload/cases/${mc.code}/arrive-point`,
        { receiverName: '中转点赵库管', returnReceiptCode: `RCP-${H.R}-2`, note: '原封接收入库' }), '中转点接收')
      const atPoint = must(await H.U.h.get(`/api/boxes/${b.code}`), '查箱到点')
      H.eq(atPoint.custodyParty, 'TRANSFER_POINT', '第二段运输后实际位置=A指定中转点')
      const late = await H.U.t1.post(`/api/misload/rehandovers/${rhCode}/return-receipt`,
        { returnReceiptCode: `RCP-${H.R}-LATE`, driverName: '旧司机' })
      H.eq(late.status, 409, '接收后迟到的退回回执不再受理')
      H.eq(late.data?.code, 'REHANDOVER_ALREADY_RECEIVED', '错误码 REHANDOVER_ALREADY_RECEIVED')

      const points = must(await H.U.p.get('/api/misload/transfer-points'), '查中转点容量')
      const tp = points.find(x => x.code === 'ZD-KN01')
      H.check(Number(tp.usedKg) >= 120, '中转点登记容量占用，剩余 ' + tp.remainingKg + 'kg')
      const closed = must(await H.U.p.post(`/api/misload/cases/${mc.code}/close`,
        { note: '转运重交结清' }), '结清')
      H.eq(closed.status, 'CLOSED', '转运路径案件结清')
      const tr = must(await H.U.pub.get(`/api/track/${b.code}`), '公开追踪')
      const seg = tr.timeline.filter(e => ['MISLOAD_TRANSIT_OUT', 'MISLOAD_REHANDED'].includes(e.action))
      H.eq(seg.length, 2, '时间线记录两段运输物理移动（离厂+到点）')
    }
  },

  {
    id: 'misload-mixed-and-conflict',
    title: '错装·A/B混箱不得凭空拆箱（安全分离后仅改A袋）；来源材料矛盾保持冻结不自动认领',
    async run(H) {
      // ---- A/B 混箱 ----
      const sealA = `ML11A-${H.R}`, sealB = `ML11B-${H.R}`
      const b = await plantBox(H, 'M11', [sealA, sealB])
      const mc = must(await H.U.p.post('/api/misload/cases', { boxCode: b.code, claimedOrgCode: 'YY-KN' }), '混箱建案')
      await misloadEvidence(H, mc.code)
      must(await H.U.p.post(`/api/misload/cases/${mc.code}/verify`, {
        sealIntact: true,
        bags: [
          { sealCode: sealA, actualOrgCode: 'YY-KN', sourceConfirmed: true, conflict: false },
          { sealCode: sealB, actualOrgCode: 'YY-RH', sourceConfirmed: true, conflict: false }
        ]
      }), '混箱核实')
      const d = must(await H.U.p.get(`/api/misload/cases/${mc.code}`), '查混箱案')
      H.eq(d.composition, 'MIXED_A_B', '核实为 A/B 混箱')
      must(await H.U.p.post(`/api/misload/cases/${mc.code}/remedy`, { remedyType: 'ON_SITE_CORRECTION' }), '选厂内更正')
      await misloadApprove(H, mc.code, '混箱')
      const noSep = await H.U.p.post(`/api/misload/cases/${mc.code}/execute-correction`, {})
      H.eq(noSep.status, 409, '无可安全分离批准办法时保持待处理')
      H.eq(noSep.data?.code, 'MIXED_NO_SAFE_SEPARATION', '错误码 MIXED_NO_SAFE_SEPARATION，不能凭空拆两箱')
      must(await H.U.p.post(`/api/misload/cases/${mc.code}/separation`, {
        method: '无菌隔离区逐袋扫码分装两个合规容器，双人复核录像', note: '经四方批准'
      }), '安全分离批准')
      const corrected = must(await H.U.p.post(`/api/misload/cases/${mc.code}/execute-correction`, {}), '分离后更正')
      H.deepEq(corrected.reissues[0].bagSealCodes, [sealA], '新委托只接管 A 袋，B 袋不一并改归')
      const bagB = must(await H.U.h.get(`/api/bags/${sealB}`), '查B袋')
      H.eq(bagB.hospitalOrgId, 1, '箱内 B 来源袋仍归仁和（机构 id=1），未被裹挟改归')
      must(await H.U.p.post(`/api/misload/cases/${mc.code}/reaccept`, {}), '再接收')
      must(await H.U.p.post(`/api/misload/cases/${mc.code}/close`, { note: '混箱分离结清' }), '混箱结清')

      // ---- 来源材料矛盾：证据不足，冻结且不自动认领 ----
      const sealC = `ML11C-${H.R}`
      const b2 = await plantBox(H, 'C11', [sealC])
      const mc2 = must(await H.U.p.post('/api/misload/cases', { boxCode: b2.code, claimedOrgCode: 'YY-KN' }), '矛盾建案')
      await misloadEvidence(H, mc2.code)
      must(await H.U.p.post(`/api/misload/cases/${mc2.code}/verify`, {
        sealIntact: true,
        bags: [{ sealCode: sealC, actualOrgCode: 'YY-KN', sourceConfirmed: false, conflict: true, note: 'A/B来源材料互相矛盾' }]
      }), '矛盾核实')
      const d2 = must(await H.U.p.get(`/api/misload/cases/${mc2.code}`), '查矛盾案')
      H.eq(d2.composition, 'CONFLICT', '核实为来源材料矛盾')
      H.eq(d2.status, 'FROZEN', '证据不足案件保持冻结')
      H.eq(d2.evidenceSufficient, false, '证据不充分')
      const choose = await H.U.p.post(`/api/misload/cases/${mc2.code}/remedy`, { remedyType: 'ON_SITE_CORRECTION' })
      H.check([409].includes(choose.status), '证据不足不能选择补救方式')
      const box2 = must(await H.U.h.get(`/api/boxes/${b2.code}`), '查矛盾箱')
      H.eq(box2.status, 'MISLOAD_FROZEN', '矛盾包仍处冻结，等待哪一方继续补证')
      const bagC = must(await H.U.h.get(`/api/bags/${sealC}`), '查矛盾袋')
      H.eq(bagC.hospitalOrgId, 1, '未凭机构重量接近自动认领，袋归属维持原登记，等待补证')
      const conflictTr = must(await H.U.pub.get(`/api/track/${b2.code}`), '公开追踪矛盾冻结包')
      const conflictRoles = conflictTr.nextSteps.map(s => s.roleLabel).join('|')
      H.check(conflictRoles.includes('医院'), '证据不足案下一步明确需要 A/B 医院继续补证：' + conflictRoles)
      H.check(conflictTr.nextSteps.some(s => s.code === 'MISLOAD_VERIFY'), '下一步含处置厂核实项，补证后可重新核实')
    }
  },

  {
    id: 'misload-disposed-and-qualification',
    title: '错装·已入处置只能事故文书纠正；无类别资格厂不得现场更正；核对位置/委托/历史责任/冻结/办理方',
    async run(H) {
      // ---- 已处置后发现归属错误 ----
      const b = await signedSingleBox(H, 'D12')
      const bc = must(await H.U.p.post('/api/disposal-batches', { manifestCodes: [b.manifestCode] }), '组批')
      must(await H.U.p.post(`/api/disposal-batches/${bc.code}/perform`,
        { deviceCode: 'DISP-1', method: '高温蒸煮（虚构工艺）' }), '处置执行')
      const mc = must(await H.U.p.post('/api/misload/cases', { boxCode: b.code, claimedOrgCode: 'YY-KN' }), '已处置建案')
      await misloadEvidence(H, mc.code)
      must(await H.U.p.post(`/api/misload/cases/${mc.code}/verify`, {
        sealIntact: true,
        bags: [{ sealCode: b.seal, actualOrgCode: 'YY-KN', sourceConfirmed: true, conflict: false }]
      }), '核实')
      const noTransfer = await H.U.p.post(`/api/misload/cases/${mc.code}/remedy`,
        { remedyType: 'TRANSFER_REHAND', transferPointCode: 'ZD-KN01' })
      H.eq(noTransfer.status, 409, '已处置不能原封转运')
      H.eq(noTransfer.data?.code, 'MISLOAD_ALREADY_DISPOSED', '错误码 MISLOAD_ALREADY_DISPOSED')
      const noCorrect = await H.U.p.post(`/api/misload/cases/${mc.code}/remedy`,
        { remedyType: 'ON_SITE_CORRECTION' })
      H.eq(noCorrect.status, 409, '已处置不能厂内更正')
      H.eq(noCorrect.data?.code, 'MISLOAD_ALREADY_DISPOSED', '错误码 MISLOAD_ALREADY_DISPOSED')
      const inc = must(await H.U.p.post(`/api/misload/cases/${mc.code}/incident`, {
        documentNo: `SG-DOC-${H.R}`, description: '处置后发现归属错误，事故与文书纠正',
        responsibleNote: '按虚构监管要求责任倒查'
      }), '事故文书登记')
      H.eq(inc.status, 'INCIDENT_DOCUMENTED', '进入事故与文书纠正')
      H.check(inc.incidents[0].code.startsWith('SG-'), '生成事故号 ' + inc.incidents[0].code)
      const stillNo = await H.U.p.post(`/api/misload/cases/${mc.code}/remedy`,
        { remedyType: 'TRANSFER_REHAND', transferPointCode: 'ZD-KN01' })
      H.eq(stillNo.data?.code, 'MISLOAD_ALREADY_DISPOSED', '事故后仍不能生成原封转运成功')
      must(await H.U.p.post(`/api/misload/cases/${mc.code}/close`, { note: '事故文书结清' }), '事故案结清')
      const boxAfterIncident = must(await H.U.h.get(`/api/boxes/${b.code}`), '查事故箱解冻')
      H.eq(boxAfterIncident.status, 'PLANT_RECEIVED', '事故文书结清后解除冻结，恢复已签收箱状态可继续空箱取回')

      // ---- 工厂类别服务资格暂停：不得纳入现场更正 ----
      const seal = `ML12-${H.R}`
      const b2 = await plantBox(H, 'Q12', [seal], 'FW-MED')
      const mc2 = must(await H.U.p.post('/api/misload/cases', { boxCode: b2.code, claimedOrgCode: 'YY-KN' }), '资格案建案')
      await misloadEvidence(H, mc2.code)
      must(await H.U.p.post(`/api/misload/cases/${mc2.code}/verify`, {
        sealIntact: true,
        bags: [{ sealCode: seal, actualOrgCode: 'YY-KN', sourceConfirmed: true, conflict: false }]
      }), '资格案核实')
      const d2 = must(await H.U.p.get(`/api/misload/cases/${mc2.code}`), '查资格案')
      H.eq(d2.eligibility.plantCategoryQualified, false, '本厂 FW-MED 服务资格暂停，预判不具备现场更正资格')
      const noQual = await H.U.p.post(`/api/misload/cases/${mc2.code}/remedy`, { remedyType: 'ON_SITE_CORRECTION' })
      H.eq(noQual.status, 409, '不具备处置资格的厂不能纳入现场更正')
      H.eq(noQual.data?.code, 'PLANT_QUALIFICATION_MISSING', '错误码 PLANT_QUALIFICATION_MISSING')

      // ---- 综合核对：实际位置、当前合法委托、历史责任、仍冻结、办理方 ----
      const tr = must(await H.U.pub.get(`/api/track/${b2.code}`), '公开追踪冻结包')
      H.eq(tr.custodian.party, 'PLANT', '冻结包实际位置仍在处置厂保管')
      H.eq(tr.misloadFrozen, true, '公开可查该包仍冻结')
      H.check(!!tr.misloadCaseCode, '追踪关联错装案件 ' + tr.misloadCaseCode)
      const roleLabels = tr.nextSteps.map(s => s.roleLabel).join('|')
      H.check(roleLabels.includes('处置厂'), '资格不足案下一步明确由处置厂继续办理（改合格中转点/转运）：' + roleLabels)
      H.check(tr.nextSteps.length >= 2, '追踪给出多个可执行下一步而非空待办')
      const md = must(await H.U.p.get(`/api/manifests/${b2.manifestCode}`), '查联单')
      H.eq(md.mandate.status, 'ACTIVE', '当前合法委托仍为原 B 联单 ACTIVE（未被非法改写）')
      const handoverEvents = (must(await H.U.h.get(`/api/boxes/${b2.code}`), '查箱历史')).custodyEvents
        .filter(e => e.action === 'CUSTODY_HANDOVER')
      H.eq(handoverEvents.length, 1, '历史交车责任事件唯一且保留，可追溯原 B 交接')
    }
  }
]

// ---------- 运行入口 ----------

export async function runVerification(options = {}) {
  const base = options.baseUrl ?? ''
  const startedAt = new Date().toISOString()

  const reset = await raw(base, 'POST', '/api/dev/reset', {})
  if (!reset.ok) throw new Error('重置基线数据失败：' + reset.status)

  const tokens = {}
  for (const a of DEMO_ACCOUNTS) {
    tokens[a.username] = await (async () => {
      const r = await raw(base, 'POST', '/api/auth/login',
        { username: a.username, password: a.password })
      if (!r.ok) throw new Error('登录失败 ' + a.username)
      return r.data.token
    })()
  }
  const U = {
    h: client(base, tokens.hospital01),
    h2: client(base, tokens.hospital02),
    kn: client(base, tokens.kangning01),
    t1: client(base, tokens.transport01),
    t2: client(base, tokens.transport02),
    p: client(base, tokens.plant01),
    p3: client(base, tokens.plant03),
    admin: client(base, tokens.admin),
    pub: client(base, null)
  }
  const R = Date.now().toString(36).toUpperCase() +
    Math.floor(Math.random() * 46656).toString(36).toUpperCase().padStart(3, '0')

  const scenarios = []
  for (const sc of SCENARIOS) {
    const checks = []
    const H = {
      base, R, U, checks,
      check: (cond, name, detail) => checks.push({ name, ok: !!cond, detail: detail ?? '' }),
      eq: (actual, expected, name) => checks.push({
        name,
        ok: actual === expected,
        detail: actual === expected ? '' : `期望 ${fmt(expected)}；实际 ${fmt(actual)}`
      }),
      deepEq: (actual, expected, name) => {
        const ok = JSON.stringify(actual) === JSON.stringify(expected)
        checks.push({ name, ok, detail: ok ? '' : `期望 ${fmt(expected)}；实际 ${fmt(actual)}` })
      }
    }
    try {
      await sc.run(H)
    } catch (e) {
      checks.push({ name: '场景执行未中断', ok: false, detail: String(e?.stack || e) })
    }
    scenarios.push({
      id: sc.id,
      title: sc.title,
      pass: checks.length > 0 && checks.every(c => c.ok),
      checks
    })
  }

  const passed = scenarios.filter(s => s.pass).length
  const checkTotal = scenarios.reduce((n, s) => n + s.checks.length, 0)
  const checkPassed = scenarios.reduce((n, s) => n + s.checks.filter(c => c.ok).length, 0)
  return {
    startedAt,
    finishedAt: new Date().toISOString(),
    runSuffix: R,
    summary: {
      scenarios: scenarios.length,
      passed,
      failed: scenarios.length - passed,
      checkTotal,
      checkPassed,
      checkFailed: checkTotal - checkPassed
    },
    scenarios
  }
}
