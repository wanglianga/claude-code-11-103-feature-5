<template>
  <div class="page">
    <div class="page-title">错装归属核实与补救案件</div>
    <div class="page-sub">
      处置厂未开包发现包件误挂其他医院联单时建案。<b>不能直接改机构编号</b>：A、B、承运方、处置厂分别保存各自原交接/封口照片/来源材料；
      证据不足先冻结，不凭重量接近自动认领。原 B 交接不删除，只标明被哪次更正引用。
    </div>

    <el-card shadow="never" style="margin-bottom:14px">
      <template #header>
        <div style="display:flex;align-items:center;gap:12px">
          <el-radio-group v-model="filter" @change="load">
            <el-radio-button label="OPEN">办理中</el-radio-button>
            <el-radio-button label="ALL">全部</el-radio-button>
          </el-radio-group>
          <el-button @click="load"><el-icon><Refresh /></el-icon>刷新</el-button>
          <span style="flex:1"></span>
          <el-button type="primary" @click="openCreate"><el-icon><Plus /></el-icon>新建错装案件</el-button>
        </div>
      </template>
      <el-table :data="rows" border size="small" @row-click="open">
        <el-table-column prop="code" label="案件号" width="140" />
        <el-table-column label="状态" width="150">
          <template #default="{row}">
            <el-tag size="small" :type="statusType(row.status)">{{ statusLabel(row.status) }}</el-tag>
            <el-tag v-if="row.frozen" size="small" type="danger" style="margin-left:4px">冻结</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="boxCode" label="箱号" width="90" />
        <el-table-column label="来源 A / 登记 B" min-width="240">
          <template #default="{row}">
            <el-tag size="small" type="success">{{ row.claimedOrgName }}</el-tag>
            <span class="muted"> 误挂于 </span>
            <el-tag size="small" type="warning">{{ row.listedOrgName }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="构成" width="120">
          <template #default="{row}">
            <el-tag size="small" :type="compositionType(row.composition)">{{ compositionLabel(row.composition) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="bagCount" label="袋数" width="70" />
        <el-table-column label="补救方式" width="130">
          <template #default="{row}">{{ remedyLabel(row.remedyType) }}</template>
        </el-table-column>
      </el-table>
    </el-card>

    <!-- ============ 建案 ============ -->
    <el-dialog v-model="createDlg" title="新建错装归属核实案件" width="520px">
      <el-alert type="warning" :closable="false" style="margin-bottom:12px"
        title="建案后该包即刻冻结，停止签收/处置；须四方补证、核实员确认实际袋码-机构关系后才能选择补救。" />
      <el-form label-width="110px">
        <el-form-item label="发现错装箱号" required>
          <el-input v-model="createForm.boxCode" placeholder="如 BXSMK1（须已实接到厂、保管方为处置厂）" />
        </el-form-item>
        <el-form-item label="实际来源机构 A" required>
          <el-select v-model="createForm.claimedOrgCode" filterable style="width:100%">
            <el-option v-for="o in hospitals" :key="o.code" :label="`${o.name}（${o.code}）`" :value="o.code" />
          </el-select>
        </el-form-item>
        <el-form-item label="标题"><el-input v-model="createForm.title" /></el-form-item>
        <el-form-item label="情况说明"><el-input v-model="createForm.description" type="textarea" :rows="3" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createDlg=false">取消</el-button>
        <el-button type="primary" @click="submitCreate">建案并冻结</el-button>
      </template>
    </el-dialog>

    <!-- ============ 案件详情 ============ -->
    <el-drawer v-model="detailDlg" size="62%" :title="cur ? `错装案件 ${cur.code}` : ''">
      <template v-if="cur">
        <el-descriptions :column="2" border size="small" style="margin-bottom:14px">
          <el-descriptions-item label="状态">
            <el-tag size="small" :type="statusType(cur.status)">{{ statusLabel(cur.status) }}</el-tag>
            <el-tag v-if="cur.frozen" size="small" type="danger" style="margin-left:6px">包件冻结中</el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="构成">
            <el-tag size="small" :type="compositionType(cur.composition)">{{ compositionLabel(cur.composition) }}</el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="箱号 / 袋码">{{ cur.boxCode }} / {{ (cur.bagSealCodes||[]).join('，') }}</el-descriptions-item>
          <el-descriptions-item label="补救方式">{{ remedyLabel(cur.remedyType) }}</el-descriptions-item>
          <el-descriptions-item label="来源医院 A">{{ cur.claimedOrgName }}</el-descriptions-item>
          <el-descriptions-item label="联单登记 B">{{ cur.listedOrgName }}</el-descriptions-item>
          <el-descriptions-item label="承运方">{{ cur.transporterOrgName || '—' }}</el-descriptions-item>
          <el-descriptions-item label="处置厂">{{ cur.plantOrgName || '—' }}</el-descriptions-item>
          <el-descriptions-item label="封口完整">{{ cur.sealIntact === null ? '未核实' : cur.sealIntact ? '完整' : '异常' }}</el-descriptions-item>
          <el-descriptions-item label="证据充分">{{ cur.evidenceSufficient === null ? '未核实' : cur.evidenceSufficient ? '充分' : '不足（冻结）' }}</el-descriptions-item>
        </el-descriptions>

        <el-alert v-if="cur.eligibility && cur.eligibility.plantCategoryQualified === false" type="error" :closable="false"
          title="本处置厂不具备该包件类别的有效服务资格，不得纳入现场更正；只能原封转往合格中转点或走事故流程。" style="margin-bottom:12px" />

        <!-- 袋码-机构核实表 -->
        <el-card v-if="(cur.bagOrgMap||[]).length" shadow="never" style="margin-bottom:14px">
          <template #header><b>核实员确认的实际袋码-机构关系</b></template>
          <el-table :data="cur.bagOrgMap" size="small" border>
            <el-table-column prop="sealCode" label="封口码" width="150" />
            <el-table-column prop="categoryCode" label="类别" width="100" />
            <el-table-column prop="registeredOrgCode" label="原登记机构" width="120" />
            <el-table-column prop="actualOrgCode" label="实际来源机构" width="120" />
            <el-table-column label="来源确认/矛盾">
              <template #default="{row}">
                <el-tag size="small" :type="row.conflict ? 'danger' : row.sourceConfirmed ? 'success' : 'info'">
                  {{ row.conflict ? '材料矛盾' : row.sourceConfirmed ? '已确认' : '未确认' }}
                </el-tag>
              </template>
            </el-table-column>
          </el-table>
        </el-card>

        <!-- 分方证据 -->
        <el-card shadow="never" style="margin-bottom:14px">
          <template #header>
            <div style="display:flex;align-items:center;gap:10px">
              <b>四方分方证据（各自保存、互不覆盖）</b>
              <el-button size="small" type="primary" @click="openEvidence">+ 提交本方证据</el-button>
            </div>
          </template>
          <el-table :data="cur.evidences" size="small" border>
            <el-table-column label="持有方" width="110">
              <template #default="{row}"><el-tag size="small">{{ partyLabel(row.ownerParty) }}</el-tag></template>
            </el-table-column>
            <el-table-column prop="evidenceType" label="类型" width="170" />
            <el-table-column prop="title" label="标题" min-width="160" />
            <el-table-column label="状态" width="100">
              <template #default="{row}">
                <el-tag size="small" :type="row.status==='SUBMITTED'?'success':'info'">
                  {{ {SUBMITTED:'有效',SUPERSEDED:'已换版',REVOKED:'已撤回'}[row.status] || row.status }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="110">
              <template #default="{row}">
                <el-button v-if="row.status==='SUBMITTED'" link type="warning" size="small"
                  @click="openEvidence(row)">换版（旧版保留）</el-button>
              </template>
            </el-table-column>
          </el-table>
        </el-card>

        <!-- 批准 -->
        <el-card shadow="never" style="margin-bottom:14px">
          <template #header><b>三方批准 + 承运方历史运送说明</b></template>
          <el-table :data="approvalRows" size="small" border>
            <el-table-column label="当事方" width="130">
              <template #default="{row}"><el-tag size="small">{{ partyLabel(row.party) }}</el-tag></template>
            </el-table-column>
            <el-table-column label="状态/口径" min-width="240">
              <template #default="{row}">
                <span v-if="row.signed">{{ row.scopeNote }}（{{ row.signerName }}）</span>
                <el-tag v-else size="small" type="info">待批准</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="170">
              <template #default="{row}">
                <el-button v-if="!row.signed" link type="primary" size="small" @click="openApprove(row.party)">批准</el-button>
                <el-button v-else link type="warning" size="small" @click="withdraw(row.party)">撤回同意</el-button>
              </template>
            </el-table-column>
          </el-table>
        </el-card>

        <!-- 办理动作 -->
        <el-card shadow="never" style="margin-bottom:14px">
          <template #header><b>办理动作</b></template>
          <div style="display:flex;gap:8px;flex-wrap:wrap">
            <el-button type="primary" :disabled="!canVerify" @click="openVerify">核实袋码-机构关系</el-button>
            <el-button type="primary" :disabled="!canChooseRemedy" @click="openRemedy">选择补救方式</el-button>
            <el-button v-if="cur.composition==='MIXED_A_B'" type="warning" :disabled="!canSeparation"
              @click="openSeparation">混箱安全分离批准</el-button>
            <el-button v-if="cur.remedyType==='TRANSFER_REHAND'" type="success" :disabled="!canExecute"
              @click="depart">① 原封离厂（第一段）</el-button>
            <el-button v-if="cur.remedyType==='TRANSFER_REHAND'" type="success" :disabled="!canArrive"
              @click="openArrive">② 中转点接收（第二段）</el-button>
            <el-button v-if="cur.remedyType==='ON_SITE_CORRECTION'" type="success" :disabled="!canExecute"
              @click="executeCorrection">执行厂内责任更正</el-button>
            <el-button type="warning" :disabled="cur.status!=='CORRECTED'" @click="reaccept">工厂再接收（解冻）</el-button>
            <el-button type="danger" plain :disabled="!canIncident" @click="openIncident">已处置→事故文书纠正</el-button>
            <el-button type="info" plain :disabled="!canClose" @click="closeCase">结清案件</el-button>
          </div>
          <el-alert v-if="cur.remedyType==='TRANSFER_REHAND'" type="info" :closable="false" style="margin-top:10px"
            title="原封转运：后续单据对应明确物理移动，责任代价是两段运输与等待；中转点须接收许可有效、类别适配、容量足够。" />
          <el-alert v-if="cur.remedyType==='ON_SITE_CORRECTION'" type="info" :closable="false" style="margin-top:10px"
            title="厂内更正不搬动实物；A 确认当前委托、B 确认被解除责任范围、工厂确认厂内保管，承运方另确认历史运送说明。" />
        </el-card>

        <!-- 重交单 / 新委托 / 事故 -->
        <el-card v-if="(cur.rehandovers||[]).length" shadow="never" style="margin-bottom:14px">
          <template #header><b>转运重交单（物理移动留痕）</b></template>
          <el-table :data="cur.rehandovers" size="small" border>
            <el-table-column prop="code" label="重交单号" width="140" />
            <el-table-column prop="transferPointCode" label="中转点" width="110" />
            <el-table-column prop="status" label="状态" width="100" />
            <el-table-column prop="driverName" label="司机" width="90" />
            <el-table-column prop="receiverName" label="接收人" width="90" />
            <el-table-column prop="returnReceiptCode" label="退回回执" width="120" />
          </el-table>
        </el-card>
        <el-card v-if="(cur.reissues||[]).length" shadow="never" style="margin-bottom:14px">
          <template #header><b>换发的新委托/领取依据（仅接管对应 A 袋码）</b></template>
          <el-table :data="cur.reissues" size="small" border>
            <el-table-column prop="code" label="委托号" width="140" />
            <el-table-column label="覆盖袋码" min-width="200">
              <template #default="{row}">{{ (row.bagSealCodes||[]).join('，') }}</template>
            </el-table-column>
            <el-table-column prop="status" label="状态" width="100" />
          </el-table>
        </el-card>
        <el-card v-if="(cur.incidents||[]).length" shadow="never" style="margin-bottom:14px">
          <template #header><b>事故与文书纠正（已处置，不能原封转运）</b></template>
          <el-table :data="cur.incidents" size="small" border>
            <el-table-column prop="code" label="事故号" width="140" />
            <el-table-column prop="documentNo" label="文书号" width="140" />
            <el-table-column prop="description" label="说明" min-width="200" />
          </el-table>
        </el-card>

        <!-- 动作时间线 -->
        <el-card shadow="never">
          <template #header><b>案件办理留痕（只追加）</b></template>
          <el-timeline>
            <el-timeline-item v-for="a in (cur.actions||[]).slice().reverse()" :key="a.id"
              :timestamp="fmtTime(a.createdAt)" placement="top">
              <b>{{ a.action }}</b>
              <div class="muted">{{ a.actorName || '系统' }} — {{ a.detail }}</div>
            </el-timeline-item>
          </el-timeline>
        </el-card>
      </template>
    </el-drawer>

    <!-- 证据对话框 -->
    <el-dialog v-model="evDlg" :title="evForm.supersedesCode ? '换版证据（旧版保留为 SUPERSEDED）' : '提交本方证据'" width="520px">
      <el-form label-width="100px">
        <el-form-item label="持有方">
          <el-select v-model="evForm.ownerParty" style="width:100%">
            <el-option v-for="p in partyOptions" :key="p" :label="partyLabel(p)" :value="p" />
          </el-select>
        </el-form-item>
        <el-form-item label="证据类型">
          <el-select v-model="evForm.evidenceType" style="width:100%">
            <el-option label="原交接记录" value="ORIGINAL_HANDOVER" />
            <el-option label="封口照片" value="SEAL_PHOTO" />
            <el-option label="来源材料" value="SOURCE_DOC" />
            <el-option label="换版封口照片" value="SEAL_PHOTO_REPLACEMENT" />
            <el-option label="其他" value="OTHER" />
          </el-select>
        </el-form-item>
        <el-form-item label="标题" required><el-input v-model="evForm.title" /></el-form-item>
        <el-form-item label="虚构文件号"><el-input v-model="evForm.fileRef" placeholder="如 FILE-A-001（不上传二进制）" /></el-form-item>
        <el-form-item label="内容说明"><el-input v-model="evForm.contentNote" type="textarea" :rows="3" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="evDlg=false">取消</el-button>
        <el-button type="primary" @click="submitEvidence">提交</el-button>
      </template>
    </el-dialog>

    <!-- 核实对话框 -->
    <el-dialog v-model="verifyDlg" title="核实员确认实际袋码-机构关系" width="600px">
      <el-form label-width="120px">
        <el-form-item label="封口是否完整">
          <el-switch v-model="verifyForm.sealIntact" active-text="完整" inactive-text="异常" />
        </el-form-item>
        <el-table :data="verifyForm.bags" size="small" border>
          <el-table-column prop="sealCode" label="封口码" width="140" />
          <el-table-column label="实际来源机构">
            <template #default="{row}">
              <el-select v-model="row.actualOrgCode" size="small" style="width:100%">
                <el-option v-for="o in hospitals" :key="o.code" :label="o.code" :value="o.code" />
              </el-select>
            </template>
          </el-table-column>
          <el-table-column label="来源确认" width="90">
            <template #default="{row}"><el-switch v-model="row.sourceConfirmed" /></template>
          </el-table-column>
          <el-table-column label="材料矛盾" width="90">
            <template #default="{row}"><el-switch v-model="row.conflict" /></template>
          </el-table-column>
        </el-table>
        <el-form-item label="核实说明" style="margin-top:12px">
          <el-input v-model="verifyForm.note" type="textarea" :rows="2" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="verifyDlg=false">取消</el-button>
        <el-button type="primary" @click="submitVerify">提交核实</el-button>
      </template>
    </el-dialog>

    <!-- 补救方式对话框 -->
    <el-dialog v-model="remedyDlg" title="选择补救方式" width="560px">
      <el-radio-group v-model="remedyForm.remedyType" style="margin-bottom:12px">
        <el-radio value="TRANSFER_REHAND">原封转运重交（两段运输，物理移动明确）</el-radio>
        <el-radio value="ON_SITE_CORRECTION">厂内责任更正（不搬实物，四方确认口径）</el-radio>
      </el-radio-group>
      <el-form v-if="remedyForm.remedyType==='TRANSFER_REHAND'" label-width="120px">
        <el-form-item label="A 指定中转点" required>
          <el-select v-model="remedyForm.transferPointCode" style="width:100%">
            <el-option v-for="tp in points" :key="tp.code"
              :label="`${tp.name}（许可${tp.permitStatus}/余${tp.remainingKg}kg）`" :value="tp.code" />
          </el-select>
        </el-form-item>
      </el-form>
      <el-form label-width="130px">
        <el-form-item label="A 当前委托口径"><el-input v-model="remedyForm.currentMandateNote" type="textarea" :rows="2" /></el-form-item>
        <el-form-item label="B 解除责任口径"><el-input v-model="remedyForm.releasedScopeNote" type="textarea" :rows="2" /></el-form-item>
        <el-form-item label="工厂厂内保管口径"><el-input v-model="remedyForm.plantCustodyNote" type="textarea" :rows="2" /></el-form-item>
        <el-form-item label="承运历史运送说明"><el-input v-model="remedyForm.transportHistoryNote" type="textarea" :rows="2" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="remedyDlg=false">取消</el-button>
        <el-button type="primary" @click="submitRemedy">确定并进入批准</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="approveDlg" title="当事方批准" width="480px">
      <el-form label-width="90px">
        <el-form-item label="当事方"><el-tag>{{ partyLabel(approveForm.party) }}</el-tag></el-form-item>
        <el-form-item label="签署口径" required>
          <el-input v-model="approveForm.scopeNote" type="textarea" :rows="3" :placeholder="scopeHint" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="approveDlg=false">取消</el-button>
        <el-button type="primary" @click="submitApprove">批准</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="separationDlg" title="A/B 混箱安全分离批准" width="480px">
      <el-alert type="warning" :closable="false" style="margin-bottom:10px"
        title="没有可安全分离的批准办法前保持待处理，软件不会凭空把一箱拆成两箱。" />
      <el-input v-model="separationForm.method" type="textarea" :rows="3" placeholder="经批准的安全分离办法" />
      <template #footer>
        <el-button @click="separationDlg=false">取消</el-button>
        <el-button type="primary" @click="submitSeparation">批准分离办法</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="arriveDlg" title="中转点接收登记（第二段运输完成）" width="480px">
      <el-form label-width="100px">
        <el-form-item label="接收人" required><el-input v-model="arriveForm.receiverName" /></el-form-item>
        <el-form-item label="退回回执号"><el-input v-model="arriveForm.returnReceiptCode" placeholder="旧司机重复回执将被拒收" /></el-form-item>
        <el-form-item label="备注"><el-input v-model="arriveForm.note" type="textarea" :rows="2" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="arriveDlg=false">取消</el-button>
        <el-button type="primary" @click="submitArrive">确认接收</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="incidentDlg" title="已处置归属错误：事故与文书纠正" width="500px">
      <el-alert type="error" :closable="false" style="margin-bottom:10px"
        title="实物已入处置，不能生成原封转运成功；只能登记事故与文书纠正。" />
      <el-form label-width="100px">
        <el-form-item label="文书号"><el-input v-model="incidentForm.documentNo" /></el-form-item>
        <el-form-item label="事故说明" required><el-input v-model="incidentForm.description" type="textarea" :rows="3" /></el-form-item>
        <el-form-item label="责任认定"><el-input v-model="incidentForm.responsibleNote" type="textarea" :rows="2" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="incidentDlg=false">取消</el-button>
        <el-button type="danger" @click="submitIncident">登记事故文书</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api, fmtTime } from '../api.js'

const rows = ref([])
const points = ref([])
const hospitals = ref([])
const filter = ref('OPEN')
const detailDlg = ref(false)
const cur = ref(null)

const createDlg = ref(false)
const createForm = reactive({ boxCode: '', claimedOrgCode: '', title: '', description: '' })
const evDlg = ref(false)
const evForm = reactive({ ownerParty: 'HOSPITAL_A', evidenceType: 'ORIGINAL_HANDOVER', title: '', fileRef: '', contentNote: '', supersedesCode: '' })
const verifyDlg = ref(false)
const verifyForm = reactive({ sealIntact: true, bags: [], note: '' })
const remedyDlg = ref(false)
const remedyForm = reactive({ remedyType: 'TRANSFER_REHAND', transferPointCode: '', currentMandateNote: '', releasedScopeNote: '', plantCustodyNote: '', transportHistoryNote: '' })
const approveDlg = ref(false)
const approveForm = reactive({ party: '', scopeNote: '' })
const separationDlg = ref(false)
const separationForm = reactive({ method: '', note: '' })
const arriveDlg = ref(false)
const arriveForm = reactive({ receiverName: '', returnReceiptCode: '', note: '' })
const incidentDlg = ref(false)
const incidentForm = reactive({ documentNo: '', description: '', responsibleNote: '' })

const partyOptions = ['HOSPITAL_A', 'HOSPITAL_B', 'TRANSPORTER', 'PLANT']

const STATUS = {
  OPEN: ['建案待补证', 'warning'], AWAITING_EVIDENCE: ['待四方补证', 'warning'], VERIFIED: ['已核实·待选补救', 'primary'],
  APPROVAL_PENDING: ['待四方批准', 'warning'], APPROVED: ['四方已批准', 'primary'], FROZEN: ['证据不足·冻结', 'danger'],
  REHANDED: ['已转运重交', 'success'], CORRECTED: ['已厂内更正·待再接收', 'success'],
  CLOSED: ['已结清', 'info'], INCIDENT_DOCUMENTED: ['事故文书纠正', 'danger'], CANCELLED: ['已撤销', 'info']
}
const statusLabel = (s) => STATUS[s]?.[0] || s
const statusType = (s) => STATUS[s]?.[1] || 'info'
const compositionLabel = (c) => ({ SINGLE_A: '单一A来源', MIXED_A_B: 'A/B混箱', CONFLICT: '材料矛盾', UNKNOWN: '未定' }[c] || c)
const compositionType = (c) => c === 'CONFLICT' ? 'danger' : c === 'MIXED_A_B' ? 'warning' : c === 'SINGLE_A' ? 'success' : 'info'
const remedyLabel = (r) => ({ TRANSFER_REHAND: '原封转运重交', ON_SITE_CORRECTION: '厂内责任更正', INCIDENT_ONLY: '事故文书' }[r] || '—')
const partyLabel = (p) => ({ HOSPITAL_A: '来源医院A', HOSPITAL_B: '登记医院B', TRANSPORTER: '承运方', PLANT: '处置厂' }[p] || p)

const approvalRows = computed(() => {
  if (!cur.value) return []
  const map = Object.fromEntries((cur.value.approvals || []).map(a => [a.party, a]))
  return partyOptions.map(p => ({ party: p, ...(map[p] || {}) }))
})
const canVerify = computed(() => cur.value && ['OPEN', 'AWAITING_EVIDENCE', 'FROZEN'].includes(cur.value.status))
const canChooseRemedy = computed(() => cur.value && ['VERIFIED', 'APPROVAL_PENDING', 'APPROVED'].includes(cur.value.status))
const canSeparation = computed(() => cur.value && cur.value.composition === 'MIXED_A_B' && !['CLOSED', 'CANCELLED'].includes(cur.value.status))
const canExecute = computed(() => cur.value && cur.value.status === 'APPROVED')
const canArrive = computed(() => cur.value && (cur.value.rehandovers || []).some(r => r.status === 'IN_TRANSIT'))
const canIncident = computed(() => cur.value && !['CLOSED', 'INCIDENT_DOCUMENTED', 'CANCELLED'].includes(cur.value.status))
const canClose = computed(() => cur.value && ['REHANDED', 'CORRECTED', 'INCIDENT_DOCUMENTED'].includes(cur.value.status))
const scopeHint = computed(() => ({
  HOSPITAL_A: '须含「委托」：A 确认当前委托仅接管对应袋码',
  HOSPITAL_B: '须含「解除」：B 确认被解除的责任范围，原交接保留',
  PLANT: '须含「保管」：工厂确认厂内保管与更正后再接收',
  TRANSPORTER: '须含「运送」：承运方确认历史运送车次/路线'
}[approveForm.party] || ''))

async function load() {
  rows.value = await api.get('/misload/cases?status=' + filter.value)
}
async function loadMeta() {
  const [hs, ps] = await Promise.all([api.get('/orgs?type=HOSPITAL'), api.get('/misload/transfer-points')])
  hospitals.value = hs
  points.value = ps
}
function openCreate() { Object.assign(createForm, { boxCode: '', claimedOrgCode: '', title: '', description: '' }); createDlg.value = true }
async function submitCreate() {
  try {
    const c = await api.post('/misload/cases', { ...createForm })
    ElMessage.success('已建案并冻结包件 ' + c.code); createDlg.value = false; await load(); openWith(c.code)
  } catch (e) { ElMessage.error(e.data?.message || e.message) }
}
async function open(row) { if (row && row.code) openWith(row.code) }
async function openWith(code) {
  cur.value = await api.get('/misload/cases/' + code); detailDlg.value = true
}
async function refreshCur() { if (cur.value) cur.value = await api.get('/misload/cases/' + cur.value.code) }

function openEvidence(row) {
  Object.assign(evForm, {
    ownerParty: row?.ownerParty || 'HOSPITAL_A', evidenceType: row ? row.evidenceType : 'ORIGINAL_HANDOVER',
    title: '', fileRef: '', contentNote: '', supersedesCode: row?.code || ''
  }); evDlg.value = true
}
async function submitEvidence() {
  try { await api.post(`/misload/cases/${cur.value.code}/evidence`, { ...evForm }); ElMessage.success('证据已保存'); evDlg.value = false; await refreshCur() }
  catch (e) { ElMessage.error(e.data?.message || e.message) }
}
function openVerify() {
  verifyForm.sealIntact = cur.value.sealIntact ?? true
  verifyForm.bags = (cur.value.bagSealCodes || []).map(s => ({ sealCode: s, actualOrgCode: cur.value.claimedOrgCode, sourceConfirmed: true, conflict: false }))
  verifyForm.note = ''; verifyDlg.value = true
}
async function submitVerify() {
  try {
    await api.post(`/misload/cases/${cur.value.code}/verify`, {
      sealIntact: verifyForm.sealIntact, bags: verifyForm.bags, note: verifyForm.note
    }); ElMessage.success('核实完成'); verifyDlg.value = false; await refreshCur()
  } catch (e) { ElMessage.error(e.data?.message || e.message) }
}
function openRemedy() {
  Object.assign(remedyForm, {
    remedyType: cur.value.remedyType || 'TRANSFER_REHAND', transferPointCode: cur.value.transferPointCode || '',
    currentMandateNote: cur.value.currentMandateNote || '', releasedScopeNote: cur.value.releasedScopeNote || '',
    plantCustodyNote: cur.value.plantCustodyNote || '', transportHistoryNote: cur.value.transportHistoryNote || ''
  }); remedyDlg.value = true
}
async function submitRemedy() {
  try { await api.post(`/misload/cases/${cur.value.code}/remedy`, { ...remedyForm }); ElMessage.success('已进入四方批准'); remedyDlg.value = false; await refreshCur() }
  catch (e) { ElMessage.error(e.data?.message || e.message) }
}
function openApprove(party) { approveForm.party = party; approveForm.scopeNote = ''; approveDlg.value = true }
async function submitApprove() {
  try { await api.post(`/misload/cases/${cur.value.code}/approve`, { ...approveForm }); ElMessage.success('已批准'); approveDlg.value = false; await refreshCur() }
  catch (e) { ElMessage.error(e.data?.message || e.message) }
}
async function withdraw(party) {
  try { await api.post(`/misload/cases/${cur.value.code}/withdraw`, { party, scopeNote: '撤回本方同意' }); ElMessage.warning('已撤回同意'); await refreshCur() }
  catch (e) { ElMessage.error(e.data?.message || e.message) }
}
async function submitSeparation() {
  try { await api.post(`/misload/cases/${cur.value.code}/separation`, { ...separationForm }); ElMessage.success('分离办法已批准'); separationDlg.value = false; await refreshCur() }
  catch (e) { ElMessage.error(e.data?.message || e.message) }
}
async function depart() {
  try {
    const { value } = await ElMessageBox.prompt('执行第一段运输的司机姓名', '原封离厂', { confirmButtonText: '离厂', inputValue: '张强' })
    await api.post(`/misload/cases/${cur.value.code}/depart`, { driverName: value, note: '第一段运输' })
    ElMessage.success('包件原封离厂'); await refreshCur()
  } catch (e) { if (e !== 'cancel') ElMessage.error(e.data?.message || e.message) }
}
function openArrive() { Object.assign(arriveForm, { receiverName: '', returnReceiptCode: '', note: '' }); arriveDlg.value = true }
async function submitArrive() {
  try { await api.post(`/misload/cases/${cur.value.code}/arrive-point`, { ...arriveForm }); ElMessage.success('中转点已接收，归属更正'); arriveDlg.value = false; await refreshCur() }
  catch (e) { ElMessage.error(e.data?.message || e.message) }
}
async function executeCorrection() {
  try { await api.post(`/misload/cases/${cur.value.code}/execute-correction`, {}); ElMessage.success('厂内责任更正完成，已换发新委托'); await refreshCur() }
  catch (e) { ElMessage.error(e.data?.message || e.message) }
}
async function reaccept() {
  try { await api.post(`/misload/cases/${cur.value.code}/reaccept`, { note: '更正后工厂再接收' }); ElMessage.success('已再接收并解冻'); await refreshCur() }
  catch (e) { ElMessage.error(e.data?.message || e.message) }
}
function openIncident() { Object.assign(incidentForm, { documentNo: '', description: '', responsibleNote: '' }); incidentDlg.value = true }
async function submitIncident() {
  try { await api.post(`/misload/cases/${cur.value.code}/incident`, { ...incidentForm }); ElMessage.warning('已登记事故文书'); incidentDlg.value = false; await refreshCur() }
  catch (e) { ElMessage.error(e.data?.message || e.message) }
}
async function closeCase() {
  try { await api.post(`/misload/cases/${cur.value.code}/close`, { note: '补救完成，案件结清' }); ElMessage.success('案件已结清'); await refreshCur(); await load() }
  catch (e) { ElMessage.error(e.data?.message || e.message) }
}
onMounted(() => { load(); loadMeta() })
</script>
