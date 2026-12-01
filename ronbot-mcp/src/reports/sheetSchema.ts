import { z } from "zod";
import {
  COLUMN_TYPES,
  MAX_COLUMN_WIDTH,
  MIN_COLUMN_WIDTH,
  TOTAL_FUNCTIONS,
  type SheetColumn,
} from "./xlsx.js";

/** Layout options shared by email_spreadsheet and email_sql_report columns. */
export const columnLayoutShape = {
  type: z.enum(COLUMN_TYPES).optional(),
  decimals: z.number().int().min(0).max(6).optional(),
  width: z.number().int().min(MIN_COLUMN_WIDTH).max(MAX_COLUMN_WIDTH).optional(),
  wrap: z.boolean().optional(),
  negative_red: z.boolean().optional(),
  total: z.enum(TOTAL_FUNCTIONS).optional(),
};

export interface ColumnLayoutInput {
  type?: SheetColumn["type"];
  decimals?: number;
  width?: number;
  wrap?: boolean;
  negative_red?: boolean;
  total?: SheetColumn["total"];
}

/** Maps the tool-facing (snake_case) column options onto a workbook SheetColumn. */
export function toSheetColumn(header: string, input: ColumnLayoutInput): SheetColumn {
  const col: SheetColumn = { header };
  if (input.type !== undefined) col.type = input.type;
  if (input.decimals !== undefined) col.decimals = input.decimals;
  if (input.width !== undefined) col.width = input.width;
  if (input.wrap !== undefined) col.wrap = input.wrap;
  if (input.negative_red !== undefined) col.negativeRed = input.negative_red;
  if (input.total !== undefined) col.total = input.total;
  return col;
}
