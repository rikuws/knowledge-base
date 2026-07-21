import { Hexagon } from "@phosphor-icons/react";

export interface ProductMarkProps {
  logoSrc?: string;
  size?: number;
}

export function ProductMark({ logoSrc = "", size = 26 }: ProductMarkProps) {
  if (logoSrc) {
    return (
      <img
        alt=""
        aria-hidden="true"
        className="product-mark-image"
        height={size}
        src={logoSrc}
      />
    );
  }
  return <Hexagon aria-hidden="true" size={size} weight="bold" />;
}
