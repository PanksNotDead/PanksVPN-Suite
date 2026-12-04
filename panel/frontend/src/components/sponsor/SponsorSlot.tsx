import type { SponsorSlot as Slot } from '@/lib/sponsors';
import type { SponsorCardVariant } from './SponsorCard';

interface SponsorSlotProps {
  slot: Slot;
  variant?: SponsorCardVariant;
  className?: string;
}

// PanksVPN: рекламные блоки отключены.
// eslint-disable-next-line @typescript-eslint/no-unused-vars
export default function SponsorSlot(_props: SponsorSlotProps) {
  return null;
}
