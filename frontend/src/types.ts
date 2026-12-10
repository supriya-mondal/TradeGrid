export type ExecutionMode = 'PAPER' | 'LIVE';
export type FeedSource = 'SIMULATOR' | 'LIVE_FEED';
export type SessionStatus = 'ACTIVE' | 'RECOVERY_PAUSED';
export type AuditSeverity = 'INFO' | 'WARN' | 'ERROR' | 'CRITICAL';
export type PositionType = 'SHORT' | 'LONG';
export type PaperScenario = 'NORMAL' | 'THIN_BOOK' | 'STALE_FEED' | 'ZERO_ASK' | 'ZERO_BID';

export type ExitMode = 'GRACEFUL' | 'EMERGENCY';
export type ExitSequenceMode = 'ALL_SHORTS_THEN_ALL_LONGS' | 'INTERLEAVED_BATCHES';
export type SafeExitState =
  | 'IDLE'
  | 'CANCELLING_OPEN_ORDERS'
  | 'RECONCILING_POSITIONS'
  | 'CLOSING_SHORTS'
  | 'HALTED_STUCK_SHORT'
  | 'CLOSING_LONGS'
  | 'COMPLETED'
  | 'CANCELLED';
export type ChaserStatus =
  | 'PLACING'
  | 'CHASING'
  | 'CANCEL_REPLACING'
  | 'ESCALATED_SAFETY_CAP'
  | 'FILLED'
  | 'FAILED_STUCK'
  | 'CANCELLED';
export type ChaserProfile = 'SHORT_EXIT' | 'LONG_EXIT' | 'ENTRY_BUY' | 'ENTRY_SELL';
export type LongStartMode = 'BEST_BID' | 'MID_PRICE';

export interface ChaserTaskSnapshot {
  chaserId: string;
  runId: string;
  tradingSymbol: string;
  profile: ChaserProfile;
  targetQty: number;
  filledQty: number;
  currentLimitPrice: number | null;
  modificationCount: number;
  maxModsBeforeReplace: number;
  status: ChaserStatus;
  currentOrderId: string | null;
  message: string;
  updatedAt: string;
}

export interface SafeExitRunSnapshot {
  runId: string;
  exitMode: ExitMode;
  sequenceMode: ExitSequenceMode;
  batchLots: number;
  state: SafeExitState;
  decisionRealMtm: number;
  shortsTotal: number;
  shortsCompleted: number;
  longsTotal: number;
  longsCompleted: number;
  stuckShorts: string[];
  activeChasers: ChaserTaskSnapshot[];
  summary: string;
  startedAt: string;
  completedAt: string | null;
}

export interface ChaserConfig {
  shortBufferTicks: number;
  shortRepriceMs: number;
  shortEscalationMs: number;
  shortSafetyCapPct: number;
  shortSafetyCapMinRupees: number;
  longStartMode: LongStartMode;
  longStepIntervalMs: number;
  longStepTicks: number;
  maxModsBeforeReplace: number;
  tickSize: number;
  defaultSequenceMode: ExitSequenceMode;
  defaultBatchLots: number;
}

export type RiskPolicyState =
  | 'DISARMED'
  | 'ARMED'
  | 'LOCKED'
  | 'TRIGGERED_DISARMED'
  | 'PAUSED_STALE_FEED'
  | 'RECOVERY_PAUSED';

export type RiskTriggerType =
  | 'LOSS_LIMIT'
  | 'PROFIT_TARGET'
  | 'LOCK_FLOOR'
  | 'LOCK_ACTIVATION';

export interface GlobalRiskPolicy {
  profitTargetEnabled: boolean;
  profitTarget: number;
  lossLimitEnabled: boolean;
  lossLimit: number;
  lockAndTrailEnabled: boolean;
  lockActivationProfit: number;
  lockInitialFloor: number;
  trailStepGain: number;
  trailStepFloor: number;
  currentLockFloor: number | null;
  lockPeakProfit: number | null;
  debounceMs: number;
  includeExcludedInMtm: boolean;
  armed: boolean;
  state: RiskPolicyState;
  lastTriggerReason: string | null;
  lastTriggeredAt: string | null;
}

export interface RiskStatusSnapshot {
  policy: GlobalRiskPolicy;
  effectiveState: RiskPolicyState;
  evaluatedMtm: number;
  eligibleRealMtm: number;
  excludedRealMtm: number;
  activeBreachType: RiskTriggerType | null;
  activeBreachElapsedMs: number;
  excludedSymbols: Record<string, boolean>;
  allowNakedOverrides: Record<string, boolean>;
  hedgeWarnings: Record<string, string[]>;
  protectedHedgeSymbols: string[];
}

export type BucketBarrierMode = 'BUCKET_BARRIER' | 'PAIRED_BY_OPTION_TYPE';
export type TriggerConditionType = 'ABOVE_OR_EQUAL' | 'BELOW_OR_EQUAL' | 'IN_RANGE';

export interface BucketPriceTrigger {
  underlying: string;
  condition: TriggerConditionType;
  thresholdPrice: number | null;
  rangeMin: number | null;
  rangeMax: number | null;
  sustainDurationMs: number;
}

export interface BucketTriggerState {
  trigger: BucketPriceTrigger;
  lastObservedPrice: number | null;
  conditionMet: boolean;
  conditionMetSince: string | null;
  sustainedMs: number;
  triggered: boolean;
  triggeredAt: string | null;
  statusNote: string;
}

export type BucketStatus =
  | 'DRAFT'
  | 'WAITING_TRIGGER'
  | 'RUNNING'
  | 'COMPLETED'
  | 'HALTED_NEEDS_ATTENTION'
  | 'CANCELLED'
  | 'RECOVERY_PAUSED';
export type WaveStatus =
  | 'PENDING'
  | 'BUY_SUBMITTED'
  | 'BUY_FILLED'
  | 'SELL_SUBMITTED'
  | 'COMPLETED'
  | 'HALTED_NEEDS_ATTENTION'
  | 'CANCELLED';
export type WaveLegStatus =
  | 'PENDING'
  | 'SUBMITTED'
  | 'CHASING'
  | 'FILLED'
  | 'REJECTED'
  | 'CANCELLED';

export interface WaveLegSlice {
  waveLegId: string;
  legId: string;
  tradingSymbol: string;
  optionType: 'CE' | 'PE';
  product: 'NRML' | 'MIS';
  side: 'BUY' | 'SELL';
  lots: number;
  quantity: number;
  filledQty: number;
  limitPrice: number;
  useChaser: boolean;
  orderId: string | null;
  chaserId: string | null;
  status: WaveLegStatus;
  retryCount: number;
  message: string;
}

export interface ExecutionWaveSnapshot {
  waveId: string;
  waveIndex: number;
  status: WaveStatus;
  legs: WaveLegSlice[];
}

export interface EntryBucketSnapshot {
  bucketId: string;
  sequential: boolean;
  barrierMode: BucketBarrierMode;
  status: BucketStatus;
  waves: ExecutionWaveSnapshot[];
  summary: string;
  legInAlert: boolean;
  createdAt: string;
  updatedAt: string;
  triggerState?: BucketTriggerState | null;
}

export interface BucketPreviewResponse {
  totalWaves: number;
  waves: ExecutionWaveSnapshot[];
  summary: string;
}

export interface ManagedPosition {
  tradingSymbol: string;
  exchange: 'NFO' | 'BFO';
  product: 'NRML' | 'MIS';
  instrumentToken: number;
  underlying: string;
  strike: number;
  expiry: string;
  optionType: 'CE' | 'PE';
  lotSize: number;
  netQty: number;
  lots: number;
  positionType: PositionType;
  averagePrice: number;
  liveRealPrice: number | null;
  realPnl: number | null;
  realizedPnl: number;
  buyQty: number;
  sellQty: number;
  buyAvg: number;
  sellAvg: number;
  thinBook: boolean;
  illiquid: boolean;
  stale: boolean;
  indeterminateAsk: boolean;
  lastTickAt: string | null;
}

export interface InstrumentQuote {
  tradingSymbol: string;
  bestBid: number | null;
  bestAsk: number | null;
  ltp: number | null;
  source: string;
  underlying?: string;
  strike?: number;
  expiry?: string;
  optionType?: 'CE' | 'PE';
  lotSize?: number;
}

export type ActivePage = 'POSITIONS' | 'ORDERS';

export interface OrderDepthRow {
  price: number;
  quantity: number;
  lots: number;
  orders: number;
}

export interface LiveDepthLevel {
  price: number;
  quantity: number;
  orders: number;
}

export interface LiveDepthSnapshot {
  instrumentToken: number;
  tradingSymbol: string;
  bids: LiveDepthLevel[];
  asks: LiveDepthLevel[];
  ltp: number;
  lastTickAt: string | null;
}

export interface InstrumentDepthView {
  tradingSymbol: string;
  exchange: 'NFO' | 'BFO';
  lotSize: number;
  tickSize: number;
  maxLotsPerOrder: number;
  bids: OrderDepthRow[];
  asks: OrderDepthRow[];
  totalBidLots: number;
  totalAskLots: number;
  bestBid: number | null;
  bestAsk: number | null;
  ltp: number | null;
  lastTickAt: string | null;
}

export interface OpenOrderDepthView {
  orderId: string;
  tradingSymbol: string;
  exchange: 'NFO' | 'BFO';
  product: 'NRML' | 'MIS';
  side: 'BUY' | 'SELL';
  orderType: string;
  price: number;
  quantity: number;
  filledQty: number;
  remainingQty: number;
  lotSize: number;
  lots: number;
  underlying: string | null;
  strike: number | null;
  expiry: string | null;
  optionType: 'CE' | 'PE' | null;
  tickSize: number;
  maxLotsPerOrder: number;
  status: string;
  statusMessage: string | null;
  placedAt: string;
  source: 'BUCKET' | 'BROKER' | 'SAFE_EXIT' | 'CHASER';
  bucketId: string | null;
  waveLegId: string | null;
  bids: OrderDepthRow[];
  asks: OrderDepthRow[];
  totalBidLots: number;
  totalAskLots: number;
  bestBid: number | null;
  bestAsk: number | null;
  ltp: number | null;
  lastTickAt: string | null;
}

export interface FeedHealthStatus {
  healthy: boolean;
  status: 'LIVE' | 'FEED_STALE';
  staleSymbols: string[];
  indeterminateAskSymbols: string[];
}

export interface IndexQuote {
  symbol: string;
  label: string;
  lastPrice: number;
  change: number;
  changePct: number;
  updatedAt: string;
}

export interface MtmSnapshot {
  mode: ExecutionMode;
  feedSource: FeedSource;
  marketOpen: boolean;
  brokerConnected: boolean;
  kiteConnected: boolean;
  sessionStatus: SessionStatus;
  totalRealMtm: number;
  totalRealizedPnl: number;
  feedHealth: FeedHealthStatus;
  positions: ManagedPosition[];
  closedPositions: ManagedPosition[];
  evaluatedAt: string;
}

export interface AuditEvent {
  id: number;
  timestamp: string;
  severity: AuditSeverity;
  category: string;
  message: string;
  metadataJson: string | null;
}

export interface DashboardSnapshotResponse {
  mtm: MtmSnapshot;
  auditEvents: AuditEvent[];
  safeExitRun: SafeExitRunSnapshot | null;
  riskStatus: RiskStatusSnapshot | null;
  buckets: EntryBucketSnapshot[];
  indices: IndexQuote[];
}

export interface Instrument {
  token: number;
  tradingSymbol: string;
  exchange: 'NFO' | 'BFO';
  underlying: string;
  strike: number;
  expiry: string;
  optionType: 'CE' | 'PE';
  lotSize: number;
  freezeQty: number;
  tickSize: number;
}

export interface UnderlyingInfo {
  underlying: string;
  strikeStep: number;
  atmStrike: number;
  expiries: string[];
}

export interface InstrumentChainResponse {
  underlying: string;
  expiry: string | null;
  strikeStep: number;
  atmStrike: number;
  availableExpiries: string[];
  instruments: Instrument[];
}
